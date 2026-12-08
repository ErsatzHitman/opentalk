package com.opentalk.android.engine

import com.opentalk.android.api.AudioCapture
import com.opentalk.android.api.CaptureException
import com.opentalk.android.api.CaptureFailure
import com.opentalk.android.api.CaptureSink
import com.opentalk.android.api.ClipboardWriter
import com.opentalk.android.api.ConfigRepository
import com.opentalk.android.api.CuePlayer
import com.opentalk.android.api.DictationController
import com.opentalk.android.api.Haptics
import com.opentalk.android.api.HistoryStore
import com.opentalk.android.api.LlmClient
import com.opentalk.android.api.MediaFocus
import com.opentalk.android.api.MicForeground
import com.opentalk.android.api.OnDeviceMode
import com.opentalk.android.api.OnDeviceStt
import com.opentalk.android.api.SecretStore
import com.opentalk.android.api.SttService
import com.opentalk.android.api.TargetTracker
import com.opentalk.android.api.TextInserter
import com.opentalk.android.api.TextPipeline
import com.opentalk.android.api.VadAnalyzer
import com.opentalk.android.data.ClearTracking
import com.opentalk.android.model.Clock
import com.opentalk.android.model.DictationUiState
import com.opentalk.android.model.Input
import com.opentalk.android.model.LevelSource
import com.opentalk.android.model.MAX_RECORDING_MS
import com.opentalk.android.model.OtConfig
import com.opentalk.android.model.RetryInfo
import com.opentalk.android.model.SttException
import com.opentalk.android.model.TargetApp
import com.opentalk.android.model.Toast
import com.opentalk.android.model.UiPhase
import com.opentalk.android.util.OtLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * The dictation controller (PLAN 6.2): a [Machine] plus the side effects of each action (preflight, mic promotion,
 * media focus, capture, cues, haptics, the cap timer and the [DictationJob]).
 *
 * Concurrency: every mutable field is guarded by one lock and the lock is NEVER held while calling a collaborator, so
 * a capture thread that calls back into [dispatch] while `capture.cancel()` joins it cannot deadlock. A transaction
 * mutates state under the lock and returns the collaborator calls to make ("effects"), which run after it. Each
 * dictation has its own [Session] and a monotonically increasing `seq`; results of a session that is no longer the
 * current one (cancelled, replaced) are dropped (port of the `dictation.rs` MAILBOX / `seq` staleness).
 *
 * `scope` supplies the dispatcher for the start sequence, the job, the cap timer and the toast timers, so tests run
 * everything in virtual time.
 */
@Suppress("unused") // `secrets` is part of the frozen constructor (PLAN 4.9); the STT service reads keys itself
class DefaultDictationController(
    private val scope: CoroutineScope,
    private val config: ConfigRepository,
    private val secrets: SecretStore,
    private val history: HistoryStore,
    private val stt: SttService,
    private val llm: LlmClient,
    private val text: TextPipeline,
    private val capture: AudioCapture,
    private val vad: VadAnalyzer,
    private val cues: CuePlayer,
    private val haptics: Haptics,
    private val mediaFocus: MediaFocus,
    private val onDevice: OnDeviceStt,
    private val targets: TargetTracker,
    private val inserter: TextInserter,
    private val clipboard: ClipboardWriter,
    private val micForeground: MicForeground,
    private val clock: Clock,
) : DictationController {

    private class Session(val seq: Long, val cfg: OtConfig) {
        val cancelFlag = AtomicBoolean(false)
        var target: TargetApp? = null
        var micLive = false
        var stopPending = false
        var capped = false
        var focusHeld = false
        var cuePlayed = false
        @Volatile var liveEngine = false
        var recordingStartMs = 0L
        var recordedMs = 0L
        var startJob: Job? = null
        var capTimer: Job? = null
        var runJob: Job? = null
    }

    private val lock = Any()
    private val machine = Machine()
    private val slot = RetrySlot()
    private val gate = PrivacyGate(config::snapshot) { (history as? ClearTracking)?.clearEpoch ?: 0L }
    private val uiState = MutableStateFlow(DictationUiState())
    private val levelBits = AtomicInteger(0)
    private var seq = 0L

    @Volatile
    private var session: Session? = null
    private var shutDown = false

    private var toastIds = 0L
    private var toast: Toast? = null
    private val toastQueue = ArrayDeque<Toast>()
    private var toastTimer: Job? = null

    private val watcher: Job = scope.launch {
        config.config.collect { cfg ->
            gate.update(cfg)
            if (!cfg.keepFailedAudio) tx { slot.clear() }
        }
    }

    override val state: StateFlow<DictationUiState> = uiState
    override val level: LevelSource = LevelSource { Float.fromBits(levelBits.get()) }
    override val retryInfo: StateFlow<RetryInfo?> = slot.info

    // ---- public API ----

    override fun dispatch(input: Input) {
        when (input) {
            // Internal bookkeeping inputs: only the controller itself may produce them.
            Input.JobDone, Input.StartFailed, Input.RetryStart -> OtLog.d(TAG, "ignored external input $input")
            else -> handle(input)
        }
    }

    override fun retryLast() {
        startRetry(null)
    }

    override fun retryEntry(entryId: Long): Boolean = startRetry(entryId)

    override fun dismissToast(id: Long) = tx { _ ->
        if (toast?.id == id) advanceToastLocked()
    }

    override fun shutdown() = tx { fx ->
        if (shutDown) return@tx
        shutDown = true
        watcher.cancel()
        session?.let { s ->
            machine.step(Input.Cancel)
            if (s.runJob != null) cancelJobLocked(s, fx) else cancelRecordingLocked(s, fx, silenced = false)
        }
        clearToastsLocked()
        slot.clear()
    }

    // ---- input handling ----

    private fun handle(input: Input) = tx { fx ->
        if (shutDown) return@tx
        val s = session
        when (machine.step(input)) {
            Action.START_RECORDING -> beginSessionLocked()
            Action.STOP_RECORDING -> if (s != null) {
                if (input == Input.CapTimer) s.capped = true
                stopRecordingLocked(s, fx)
            }
            Action.CANCEL_RECORDING -> if (s != null) cancelRecordingLocked(s, fx, silenced = input == Input.CaptureSilenced)
            Action.CANCEL_JOB -> if (s != null) cancelJobLocked(s, fx)
            Action.NONE -> Unit
        }
    }

    private fun beginSessionLocked() {
        val s = Session(++seq, config.snapshot())
        session = s
        clearToastsLocked()
        levelBits.set(0)
        s.startJob = scope.launch { runStart(s) }
    }

    private fun stopRecordingLocked(s: Session, fx: Effects) {
        s.capTimer?.cancel()
        if (!s.micLive) {
            // Stop while the recorder is still coming up (port of `stop_pending`): honoured as soon as it is live.
            s.stopPending = true
            return
        }
        s.recordedMs = (clock.nowMs() - s.recordingStartMs).coerceAtLeast(0)
        levelBits.set(0)
        fx += { haptics.stop() }
        launchJobLocked(s, if (s.liveEngine) JobSource.Live else JobSource.Recorded, s.target)
    }

    /**
     * Stops the recorder or recognizer of [s]. Skipped when a newer session already exists: its own start clears any
     * leftover (`capture.start` and `startLive` both cancel first), and a late cancel here would kill the new recorder.
     */
    private fun cancelEngineEffect(s: Session, live: Boolean): () -> Unit = {
        val newer = synchronized(lock) { session.let { it != null && it !== s } }
        if (!newer) {
            if (live) onDevice.cancelLive() else capture.cancel()
        }
    }

    private fun cancelRecordingLocked(s: Session, fx: Effects, silenced: Boolean) {
        s.cancelFlag.set(true)
        s.capTimer?.cancel()
        s.startJob?.cancel()
        session = null
        levelBits.set(0)
        val live = s.liveEngine
        fx += cancelEngineEffect(s, live)
        releaseFocusLocked(s, fx)
        if (silenced) {
            // The OS zero-filled the recorder: never "We didn't catch that", and re-promote the service next time.
            showToastsLocked(listOf(ToastCatalog.captureFailure(CaptureFailure.SILENCED)))
            fx += { haptics.error() }
            fx += { micForeground.invalidate() }
        } else {
            fx += { haptics.cancel() }
        }
    }

    private fun cancelJobLocked(s: Session, fx: Effects) {
        s.cancelFlag.set(true)
        s.runJob?.cancel()
        s.startJob?.cancel()
        s.capTimer?.cancel()
        session = null
        levelBits.set(0)
        val live = s.liveEngine
        fx += cancelEngineEffect(s, live)
        releaseFocusLocked(s, fx)
        fx += { haptics.cancel() }
    }

    // ---- the start sequence (PLAN 6.2 steps 1-7) ----

    private suspend fun runStart(s: Session) {
        try {
            runStartSteps(s)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Nothing in the start sequence may take the process down or leave the session stuck in PREPARING.
            OtLog.e(TAG, "start sequence crashed: ${e.javaClass.simpleName}")
            failStart(s, ToastCatalog.generic())
        }
    }

    private suspend fun runStartSteps(s: Session) {
        val cfg = s.cfg
        val target = targets.snapshot()
        if (!update(s) { s.target = target }) return

        // 2. preflight: the cloud engine needs a key; the on-device engine needs a recognizer.
        val local = cfg.stt.engine == DictationJob.ENGINE_LOCAL
        val preflight: Toast? = if (local) {
            if (onDevice.mode == OnDeviceMode.UNAVAILABLE) {
                ToastCatalog.onDeviceUnavailable()
            } else {
                null
            }
        } else {
            stt.preflight(cfg)?.let { ToastCatalog.preflightFailure(it, DictationJob.providerName(cfg)) }
        }
        if (preflight != null) return failStart(s, preflight)

        // 3. warm the connections, then make sure the process may record.
        if (!local) stt.prewarm(cfg)
        llm.prewarm(cfg)
        val ensured = micForeground.ensure()
        if (!isCurrent(s)) return
        ToastCatalog.micEnsure(ensured)?.let { return failStart(s, it) }

        // 4. media focus
        if (cfg.pauseMedia) {
            mediaFocus.acquire()
            val stale = !update(s) { s.focusHeld = true }
            if (stale) {
                mediaFocus.release()
                return
            }
        }

        // 5. capture (or the LIVE recognizer, which owns the microphone itself)
        val live = local && onDevice.mode == OnDeviceMode.LIVE
        // Under the lock: cancel paths read it there to pick cancelLive() over capture.cancel().
        if (!update(s) { s.liveEngine = live }) return
        try {
            if (live) {
                onDevice.startLive(
                    DictationJob.languageOrNull(cfg),
                    DictationJob.hints(cfg),
                    { setLevel(s, it) },
                    { onEngineEnded(s) },
                )
            } else {
                val discardMs = if (cfg.audioCues) cues.startDurationMs + START_CUE_MARGIN_MS else 0L
                capture.start(cfg.micDeviceAndroid, discardMs, Sink(s))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: CaptureException) {
            OtLog.w(TAG, "capture start failed: ${e.failure}")
            if (e.failure == CaptureFailure.SILENCED) micForeground.invalidate()
            return failStart(s, ToastCatalog.captureFailure(e.failure))
        } catch (e: SttException) {
            OtLog.w(TAG, "on-device start failed: ${e.code}")
            return failStart(s, ToastCatalog.sttFailure(e, DictationJob.providerName(cfg), canRetry = false))
        } catch (e: Exception) {
            OtLog.e(TAG, "capture start crashed: ${e.javaClass.simpleName}")
            return failStart(s, ToastCatalog.captureFailure(CaptureFailure.START_FAILED))
        }

        // 6. the microphone is live
        tx { fx ->
            if (!isCurrentLocked(s)) {
                // Cancelled while the recorder was starting: whatever arrived late is discarded.
                fx += cancelEngineEffect(s, live)
                releaseFocusLocked(s, fx)
                return@tx
            }
            s.micLive = true
            s.recordingStartMs = clock.nowMs()
            if (s.stopPending) {
                // A stop was already requested: go straight to the job; no start cue was played, so no stop cue.
                s.recordedMs = 0
                launchJobLocked(s, if (live) JobSource.Live else JobSource.Recorded, s.target)
            } else {
                s.capTimer = scope.launch {
                    delay(MAX_RECORDING_MS)
                    if (isCurrent(s)) handle(Input.CapTimer)
                }
                s.cuePlayed = cfg.audioCues
                fx += { haptics.start() }
                if (cfg.audioCues) fx += { cues.playStart() }
            }
        }
    }

    private fun failStart(s: Session, toast: Toast) = tx { fx ->
        if (!isCurrentLocked(s)) return@tx
        // A stop tapped while the recorder was still coming up has already moved the machine to THINKING, where
        // StartFailed is ignored: finish that phase instead so the controller does not stay stuck there.
        machine.step(if (machine.phase == Phase.THINKING) Input.JobDone else Input.StartFailed)
        session = null
        levelBits.set(0)
        releaseFocusLocked(s, fx)
        showToastsLocked(listOf(toast))
        fx += { haptics.error() }
    }

    /** Runs [block] under the lock when [s] is still the current session; false when it is stale. */
    private inline fun update(s: Session, block: () -> Unit): Boolean = synchronized(lock) {
        if (!isCurrentLocked(s)) return@synchronized false
        block()
        publishLocked()
        true
    }

    private fun isCurrent(s: Session): Boolean = synchronized(lock) { isCurrentLocked(s) }

    private fun isCurrentLocked(s: Session): Boolean = !shutDown && session === s && !s.cancelFlag.get()

    // ---- the job ----

    private fun launchJobLocked(s: Session, source: JobSource, target: TargetApp?) {
        val job = DictationJob(
            cfg = s.cfg,
            source = source,
            startTarget = target,
            ticket = gate.ticket(),
            tStopMs = clock.nowMs(),
            capped = s.capped,
            liveSpeechMs = s.recordedMs,
            cancelled = { s.cancelFlag.get() },
            onStopped = { afterStop(s) },
            d = JobDeps(capture, vad, stt, onDevice, text, inserter, targets, clipboard, history, clock),
        )
        s.runJob = scope.launch { finishJob(s, runGuarded(job)) }
    }

    private suspend fun runGuarded(job: DictationJob): JobOutcome = try {
        job.run()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        OtLog.e(TAG, "dictation job crashed: ${e.javaClass.simpleName}")
        JobOutcome.Finished(listOf(ToastCatalog.generic()), null, clearsSlot = false, error = true)
    }

    /** Called by the job right after the recorder is stopped: the stop cue (not recorded), then the media resumes. */
    private fun afterStop(s: Session) = tx { fx ->
        if (!isCurrentLocked(s)) return@tx
        if (s.cuePlayed && s.cfg.audioCues) fx += { cues.playStop() }
        releaseFocusLocked(s, fx)
    }

    private fun finishJob(s: Session, outcome: JobOutcome) = tx { fx ->
        if (!isCurrentLocked(s)) return@tx // stale: cancelled or replaced while it ran
        machine.step(Input.JobDone)
        session = null
        levelBits.set(0)
        releaseFocusLocked(s, fx)
        if (outcome is JobOutcome.Finished) {
            if (outcome.clearsSlot) slot.clear()
            outcome.held?.let { slot.put(it) }
            showToastsLocked(outcome.toasts)
            if (outcome.error) fx += { haptics.error() }
        }
    }

    // ---- retry ----

    private fun startRetry(expectedEntryId: Long?): Boolean {
        var started = false
        tx { _ ->
            if (shutDown || machine.phase != Phase.IDLE) return@tx
            if (!config.snapshot().keepFailedAudio) slot.clear()
            val peeked = slot.peek() ?: return@tx
            if (expectedEntryId != null && peeked.entryId != expectedEntryId) return@tx
            val held = slot.take() ?: return@tx
            machine.step(Input.RetryStart)
            val s = Session(++seq, config.snapshot())
            session = s
            clearToastsLocked()
            levelBits.set(0)
            started = true
            s.runJob = scope.launch {
                // The target is re-snapshotted; VAD is not re-run and the engine is always batch.
                val target = targets.snapshot()
                if (!update(s) { s.target = target }) return@launch
                val job = DictationJob(
                        cfg = s.cfg,
                        source = JobSource.Kept(held.audio, held.speechMs),
                        startTarget = target,
                        ticket = gate.ticket(),
                        tStopMs = clock.nowMs(),
                        capped = false,
                        liveSpeechMs = 0,
                        cancelled = { s.cancelFlag.get() },
                        onStopped = {},
                        d = JobDeps(capture, vad, stt, onDevice, text, inserter, targets, clipboard, history, clock),
                )
                finishJob(s, runGuarded(job))
            }
        }
        return started
    }

    // ---- capture callbacks ----

    private inner class Sink(private val s: Session) : CaptureSink {
        override fun onLevel(level: Float) = setLevel(s, level)

        override fun onSilenced() {
            if (session === s) handle(Input.CaptureSilenced)
        }
    }

    private fun setLevel(s: Session, level: Float) {
        if (session === s) levelBits.set(level.coerceIn(0f, 1f).toBits())
    }

    private fun onEngineEnded(s: Session) {
        if (session === s) handle(Input.EngineFinished)
    }

    // ---- focus ----

    private fun releaseFocusLocked(s: Session, fx: Effects) {
        if (!s.focusHeld) return
        s.focusHeld = false
        fx += { mediaFocus.release() }
    }

    // ---- toasts ----

    private fun showToastsLocked(list: List<Toast>) {
        clearToastsLocked()
        if (list.isEmpty()) return
        val withIds = list.map { it.copy(id = ++toastIds) }
        toast = withIds.first()
        toastQueue.addAll(withIds.drop(1))
        armToastTimerLocked()
    }

    private fun clearToastsLocked() {
        toastTimer?.cancel()
        toastTimer = null
        toast = null
        toastQueue.clear()
    }

    private fun advanceToastLocked() {
        toastTimer?.cancel()
        toastTimer = null
        toast = toastQueue.removeFirstOrNull()
        armToastTimerLocked()
    }

    /**
     * Safety net: the bubble normally dismisses a toast after its hold time (and its exit animation); if nobody does
     * (bubble hidden, service gone), the toast must not stay in the state forever or block the next queued toast.
     */
    private fun armToastTimerLocked() {
        val t = toast ?: return
        toastTimer = scope.launch {
            delay(t.holdMs + TOAST_GRACE_MS)
            dismissToast(t.id)
        }
    }

    // ---- state publishing ----

    private fun publishLocked() {
        val s = session
        val phase = when (machine.phase) {
            Phase.IDLE -> UiPhase.IDLE
            Phase.RECORDING -> if (s?.micLive == true) UiPhase.RECORDING else UiPhase.PREPARING
            Phase.THINKING -> UiPhase.THINKING
        }
        uiState.value = DictationUiState(
            phase = phase,
            toast = toast,
            canRetry = slot.info.value != null,
            target = s?.target,
            micLive = s?.micLive == true && machine.phase == Phase.RECORDING,
            elapsedMs = s?.recordedMs ?: 0,
        )
    }

    /** Collaborator calls collected by a transaction, run after the lock is released. */
    private class Effects {
        private val list = ArrayList<() -> Unit>(4)
        operator fun plusAssign(effect: () -> Unit) {
            list += effect
        }

        fun run() {
            for (e in list) {
                try {
                    e()
                } catch (t: Exception) {
                    OtLog.w(TAG, "side effect failed: ${t.javaClass.simpleName}")
                }
            }
        }
    }

    private inline fun tx(block: (Effects) -> Unit) {
        val fx = Effects()
        synchronized(lock) {
            block(fx)
            publishLocked()
        }
        fx.run()
    }

    private companion object {
        const val TAG = "Dictation"
        const val START_CUE_MARGIN_MS = 40L
        const val TOAST_GRACE_MS = 2_000L
    }
}
