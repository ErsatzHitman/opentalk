package com.opentalk.android.engine

import com.opentalk.android.api.AudioCapture
import com.opentalk.android.api.ClipboardWriter
import com.opentalk.android.api.HistoryStore
import com.opentalk.android.api.OnDeviceStt
import com.opentalk.android.api.SttService
import com.opentalk.android.api.TargetTracker
import com.opentalk.android.api.TextInserter
import com.opentalk.android.api.TextPipeline
import com.opentalk.android.api.VadAnalyzer
import com.opentalk.android.model.Clock
import com.opentalk.android.model.CleanedText
import com.opentalk.android.model.CopyReason
import com.opentalk.android.model.HistoryEntry
import com.opentalk.android.model.HistoryStatus
import com.opentalk.android.model.InsertOptions
import com.opentalk.android.model.InsertResult
import com.opentalk.android.model.OtConfig
import com.opentalk.android.model.PcmAudio
import com.opentalk.android.model.RewriteState
import com.opentalk.android.model.SttErrorCode
import com.opentalk.android.model.SttException
import com.opentalk.android.model.SttProviderId
import com.opentalk.android.model.TRIM_PAD_MS
import com.opentalk.android.model.TargetApp
import com.opentalk.android.model.Toast
import com.opentalk.android.model.Transcript
import com.opentalk.android.util.OtLog
import kotlinx.coroutines.CancellationException

/** The collaborators a [DictationJob] works with. */
internal class JobDeps(
    val capture: AudioCapture,
    val vad: VadAnalyzer,
    val stt: SttService,
    val onDevice: OnDeviceStt,
    val text: TextPipeline,
    val inserter: TextInserter,
    val targets: TargetTracker,
    val clipboard: ClipboardWriter,
    val history: HistoryStore,
    val clock: Clock,
)

/** Where the job gets its speech from. */
internal sealed interface JobSource {
    /** The microphone capture is stopped and analysed by the job. */
    data object Recorded : JobSource

    /** On-device LIVE recognizer: the text comes from `stopLive()`; there is no audio. */
    data object Live : JobSource

    /** A retry: audio kept after a failure or a discard (VAD is not re-run). */
    class Kept(val audio: PcmAudio, val speechMs: Long) : JobSource
}

/** What a job tells the controller. A cancelled job is dropped by the controller, so it reports [Cancelled]. */
internal sealed interface JobOutcome {
    data object Cancelled : JobOutcome

    /**
     * @property toasts shown in order (at most "Copied" followed by one error card).
     * @property held audio to put into the RetrySlot (null = nothing to keep).
     * @property clearsSlot the slot is emptied before [held] is stored (delivery, or a newer failure).
     * @property error an error card is among [toasts] (the controller plays the error haptic).
     */
    class Finished(
        val toasts: List<Toast>,
        val held: HeldAudio?,
        val clearsSlot: Boolean,
        val error: Boolean,
    ) : JobOutcome
}

/**
 * One transcription job, port of `run_job` (`dictation.rs:898-1020`): stop + VAD -> STT -> cleanup -> delivery ->
 * history. Runs off the UI thread and checks [cancelled] after STT, after cleanup and before insertion; a cancelled
 * job stores and inserts nothing. History rows are written through the privacy [ticket] only.
 *
 * Nothing here logs dictated text, only sizes and codes.
 *
 * @param onStopped invoked right after the recorder is stopped (so the stop cue is not recorded); the controller
 *   plays the stop cue and releases the media focus there.
 * @param liveSpeechMs duration of the LIVE recording (the recognizer reports no VAD statistics).
 */
internal class DictationJob(
    private val cfg: OtConfig,
    private val source: JobSource,
    private val startTarget: TargetApp?,
    private val ticket: PrivacyGate.Ticket,
    private val tStopMs: Long,
    private val capped: Boolean,
    private val liveSpeechMs: Long,
    private val cancelled: () -> Boolean,
    private val onStopped: () -> Unit,
    private val d: JobDeps,
) {
    suspend fun run(): JobOutcome {
        var speechMs: Long
        val audio: PcmAudio?
        val untrimmed: PcmAudio?
        when (source) {
            JobSource.Recorded -> {
                val captured = d.capture.stop()
                onStopped()
                val stats = d.vad.analyze(captured.pcm.samples)
                OtLog.i(
                    TAG,
                    "recording stopped: ${captured.pcm.durationMs} ms captured, ${stats.speechMs} ms speech, " +
                        "deviceLost=${captured.deviceLost}",
                )
                if (cancelled()) return JobOutcome.Cancelled
                if (stats.isSilent) return discard(captured.pcm, stats.speechMs, "")
                audio = d.vad.trim(captured.pcm, TRIM_PAD_MS)
                untrimmed = captured.pcm
                speechMs = stats.speechMs
            }
            is JobSource.Kept -> {
                audio = source.audio
                untrimmed = source.audio
                speechMs = source.speechMs
            }
            JobSource.Live -> {
                audio = null
                untrimmed = null
                speechMs = liveSpeechMs
            }
        }

        val transcript = try {
            transcribe(audio)
        } catch (e: CancellationException) {
            throw e
        } catch (e: SttException) {
            if (cancelled()) return JobOutcome.Cancelled
            if (e.code == SttErrorCode.NO_SPEECH) return discard(untrimmed, speechMs, "")
            return failure(e, audio, speechMs)
        } catch (e: Exception) {
            if (cancelled()) return JobOutcome.Cancelled
            OtLog.e(TAG, "transcription crashed: ${e.javaClass.simpleName}")
            return failure(SttException(SttErrorCode.OTHER, "Transcription failed."), audio, speechMs)
        } finally {
            if (source === JobSource.Live) onStopped()
        }
        if (cancelled()) return JobOutcome.Cancelled

        val cleaned = clean(transcript, speechMs)
        if (cancelled()) return JobOutcome.Cancelled
        if (cleaned.text.isBlank()) {
            if (cleaned.rewrite == RewriteState.NothingToRewrite) {
                if (cfg.saveDiscarded) record(entry(HistoryStatus.DISCARDED, startTarget, speechMs, transcript, raw = cleaned.raw))
                return JobOutcome.Finished(listOf(ToastCatalog.nothingToRewrite()), null, clearsSlot = false, error = true)
            }
            return discard(untrimmed, speechMs, cleaned.raw, transcript)
        }
        return deliver(cleaned, transcript, speechMs)
    }

    private suspend fun transcribe(audio: PcmAudio?): Transcript = when {
        source === JobSource.Live ->
            Transcript(d.onDevice.stopLive(), null, LOCAL_PROVIDER, cfg.stt.localModel.ifBlank { ON_DEVICE_MODEL })
        cfg.stt.engine == ENGINE_LOCAL ->
            d.onDevice.transcribe(requireNotNull(audio), languageOrNull(cfg), hints(cfg))
        else -> d.stt.transcribe(requireNotNull(audio), cfg)
    }

    private suspend fun clean(transcript: Transcript, speechMs: Long): CleanedText = try {
        d.text.clean(transcript.text, transcript.detectedLanguage, speechMs, cfg)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        OtLog.w(TAG, "text pipeline failed (${e.javaClass.simpleName}); using the raw transcript")
        CleanedText(transcript.text, transcript.text.trim(), false, null, 0, RewriteState.None, 0, null)
    }

    /** Step 5-6 of PLAN 6.2: insert (or copy), then write the history row and build the toasts. */
    private suspend fun deliver(cleaned: CleanedText, transcript: Transcript, speechMs: Long): JobOutcome {
        // Retarget at paste time: the app in front now (own package excluded by the tracker), else the start target.
        val target = if (cfg.autoPaste) (d.targets.snapshot() ?: startTarget) else startTarget
        if (cancelled()) return JobOutcome.Cancelled
        var copied = false
        var problem: Toast? = null
        if (cfg.autoPaste) {
            when (val r = d.inserter.insert(cleaned.text, InsertOptions(cfg.smartSpacing, cfg.keepInClipboard, target))) {
                is InsertResult.Inserted -> Unit
                is InsertResult.CopiedOnly -> {
                    copied = true
                    problem = ToastCatalog.pasteProblem(r.reason)
                    OtLog.i(TAG, "copied instead of inserted: ${r.reason}")
                }
                InsertResult.ClipboardFailed -> problem = ToastCatalog.pasteProblem(CopyReason.INSERT_FAILED)
            }
        } else if (d.clipboard.setText(cleaned.text, true)) {
            copied = true
        } else {
            problem = ToastCatalog.pasteProblem(CopyReason.INSERT_FAILED)
        }

        val delivered = entry(
            HistoryStatus.OK, target, speechMs, transcript,
            text = cleaned.text, raw = cleaned.raw,
            latencyMs = (d.clock.nowMs() - tStopMs).coerceAtLeast(0),
            aiCleaned = cleaned.aiCleaned, cleanupFailed = cleaned.cleanupError != null,
            rewritten = cleaned.rewrite == RewriteState.Done, original = cleaned.original,
        )
        record(delivered)

        val rewriteWarn = (cleaned.rewrite as? RewriteState.Failed)?.let { ToastCatalog.rewriteFallback(it.error) }
        val card = problem ?: rewriteWarn ?: if (capped) ToastCatalog.recordingLimit() else null
        val toasts = buildList {
            if (copied) add(ToastCatalog.copied())
            card?.let { add(it) }
        }
        return JobOutcome.Finished(toasts, null, clearsSlot = true, error = card != null)
    }

    /** Silent audio / `NO_SPEECH` / empty cleaned text: optional DISCARDED row, and the audio for "Recover recording". */
    private suspend fun discard(untrimmed: PcmAudio?, speechMs: Long, raw: String, transcript: Transcript? = null): JobOutcome {
        var id: Long? = null
        if (cfg.saveDiscarded) id = record(entry(HistoryStatus.DISCARDED, startTarget, speechMs, transcript, raw = raw))
        val held = if (untrimmed != null && id != null && cfg.keepFailedAudio && ticket.keepsAudio()) {
            HeldAudio(untrimmed, speechMs, id, discarded = true, ticket = ticket)
        } else {
            null
        }
        return JobOutcome.Finished(listOf(ToastCatalog.noSpeech()), held, clearsSlot = false, error = false)
    }

    /** STT failure: FAILED row first, then the audio (trimmed) for exactly one retry when allowed. */
    private suspend fun failure(e: SttException, audio: PcmAudio?, speechMs: Long): JobOutcome {
        OtLog.w(TAG, "transcription failed: code=${e.code} status=${e.status}")
        val id = record(entry(HistoryStatus.FAILED, startTarget, speechMs, null, error = e.userMessage))
        val held = if (audio != null && cfg.keepFailedAudio && ticket.keepsAudio()) {
            HeldAudio(audio, speechMs, id, discarded = false, ticket = ticket)
        } else {
            null
        }
        val toast = ToastCatalog.sttFailure(e, providerName(cfg), canRetry = held != null)
        return JobOutcome.Finished(listOf(toast), held, clearsSlot = true, error = true)
    }

    /** Appends [entry] through the privacy ticket; returns its id, or null when nothing was written. */
    private suspend fun record(entry: HistoryEntry): Long? {
        val stamped = entry.copy(id = d.history.nextId(), ts = d.clock.nowMs())
        return try {
            if (ticket.append { d.history.append(stamped) }) stamped.id else null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            OtLog.w(TAG, "history write failed: ${e.javaClass.simpleName}")
            null
        }
    }

    private fun entry(
        status: HistoryStatus,
        target: TargetApp?,
        speechMs: Long,
        transcript: Transcript?,
        text: String = "",
        raw: String = "",
        error: String? = null,
        latencyMs: Long = 0,
        aiCleaned: Boolean = false,
        cleanupFailed: Boolean = false,
        rewritten: Boolean = false,
        original: String? = null,
    ) = HistoryEntry(
        text = text,
        raw = raw,
        status = status,
        error = error,
        appName = target?.label,
        appExe = target?.packageName,
        provider = historyProvider(cfg),
        model = historyModel(cfg, transcript),
        durationMs = speechMs,
        latencyMs = latencyMs,
        aiCleaned = aiCleaned,
        cleanupFailed = cleanupFailed,
        rewritten = rewritten,
        original = original,
    )

    internal companion object {
        private const val TAG = "DictationJob"
        const val ENGINE_LOCAL = "local"
        const val LOCAL_PROVIDER = "local"
        const val ON_DEVICE_MODEL = "android"

        /** The language hint for the on-device recognizer (null = automatic). */
        fun languageOrNull(cfg: OtConfig): String? = cfg.language.trim().takeIf { it.isNotEmpty() && it != "auto" }

        /** Dictionary words and snippet triggers, biasing the on-device recognizer. */
        fun hints(cfg: OtConfig): List<String> = (cfg.dictionary + cfg.snippets.map { it.trigger }).filter { it.isNotBlank() }.distinct()

        /** Display name of the configured cloud provider ("OpenAI"), falling back to the wire id. */
        fun providerName(cfg: OtConfig): String =
            if (cfg.stt.engine == ENGINE_LOCAL) "On-device" else SttProviderId.fromWire(cfg.stt.provider)?.displayName ?: cfg.stt.provider

        /** The `provider` a history row records: the cloud provider's id, or `local`. */
        fun historyProvider(cfg: OtConfig): String = if (cfg.stt.engine == ENGINE_LOCAL) LOCAL_PROVIDER else cfg.stt.provider

        fun historyModel(cfg: OtConfig, transcript: Transcript?): String = when {
            cfg.stt.engine == ENGINE_LOCAL -> cfg.stt.localModel.ifBlank { transcript?.model ?: ON_DEVICE_MODEL }
            transcript != null && transcript.model.isNotBlank() -> transcript.model
            cfg.stt.provider == SttProviderId.CUSTOM.wire -> cfg.stt.customModel
            else -> cfg.stt.models[cfg.stt.provider].orEmpty()
        }
    }
}
