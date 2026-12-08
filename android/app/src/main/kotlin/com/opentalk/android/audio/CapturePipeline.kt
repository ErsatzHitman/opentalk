package com.opentalk.android.audio

import com.opentalk.android.api.CaptureSink
import com.opentalk.android.model.MAX_RECORDING_MS
import com.opentalk.android.model.SAMPLE_RATE
import com.opentalk.android.util.OtLog
import kotlin.math.max
import kotlin.math.min

/**
 * The thread-agnostic part of a capture session (PLAN 9): everything the reader thread does with the samples it
 * reads, in this order:
 *
 *  1. convert to 16 kHz with [Resampler] when the source runs at another rate (so everything below sees 16 kHz);
 *  2. drop the first [discardLeadingMs] (the start cue would otherwise be picked up as speech);
 *  3. run the [LevelMeter] and report each 10 ms hop to [CaptureSink.onLevel];
 *  4. run the [SilenceProbe] over the first 300 ms that were kept and report [CaptureSink.onSilenced] once;
 *  5. append to the RAM buffer (hard cap [MAX_RECORDING_MS]) and report [CaptureSink.onPcm].
 *
 * Methods are called from the reader thread; [snapshot] may be called from another thread. Sink callbacks that throw
 * are logged and swallowed so a UI bug cannot kill the recording.
 */
internal class CapturePipeline(
    sourceRate: Int,
    discardLeadingMs: Long,
    private val sink: CaptureSink,
    probeEnabled: Boolean,
    private val clientSilenced: () -> Boolean,
    private val maxSamples: Int = (MAX_RECORDING_MS * SAMPLE_RATE / 1000).toInt(),
) {
    private val resampler: Resampler? = Resampler.create(sourceRate, SAMPLE_RATE)
    private val meter = LevelMeter()
    private val probe: SilenceProbe? = if (probeEnabled) SilenceProbe() else null
    private var discardRemaining: Long = max(discardLeadingMs, 0) * SAMPLE_RATE / 1000
    private var sinceClientCheck = 0
    private var silencedReported = false

    private val lock = Any()
    private var buffer = ShortArray(RESERVE_SAMPLES)
    private var size = 0

    /** True once the hard cap dropped audio. */
    @Volatile
    var capped = false
        private set

    init {
        if (resampler != null) OtLog.i(TAG, "source runs at $sourceRate Hz; converting to $SAMPLE_RATE Hz")
    }

    /** Feeds [count] samples read from the source. [raw] is only used during the call. */
    fun feed(raw: ShortArray, count: Int) {
        if (count <= 0) return
        if (resampler == null) {
            consume(raw, count)
        } else {
            val converted = resampler.processShorts(raw, count)
            consume(converted, converted.size)
        }
    }

    /** Flushes the resampler tail. Call once after the last [feed]. */
    fun finish() {
        val r = resampler ?: return
        val tail = r.finishShorts()
        consume(tail, tail.size)
    }

    /** What has been kept so far (a copy). */
    fun snapshot(): ShortArray = synchronized(lock) { buffer.copyOf(size) }

    val keptSamples: Int get() = synchronized(lock) { size }

    fun clear() = synchronized(lock) {
        size = 0
        buffer = ShortArray(0)
    }

    private fun consume(frame0: ShortArray, count0: Int) {
        var frame = frame0
        var count = count0
        if (discardRemaining > 0) {
            val drop = min(discardRemaining, count.toLong()).toInt()
            discardRemaining -= drop
            if (drop >= count) return
            frame = frame.copyOfRange(drop, count)
            count -= drop
        }
        guarded("onLevel") { meter.push(frame, count) { hop -> sink.onLevel(hop.level) } }
        probe?.let { checkProbe(it, frame, count) }
        val kept = append(frame, count)
        if (kept > 0) guarded("onPcm") { sink.onPcm(frame, kept) }
    }

    private fun checkProbe(p: SilenceProbe, frame: ShortArray, count: Int) {
        if (p.state != SilenceProbe.State.PENDING) return
        p.push(frame, count)
        if (p.state == SilenceProbe.State.PENDING) {
            // AudioRecordingConfiguration.isClientSilenced is a binder call: ask about every 100 ms of audio only.
            sinceClientCheck += count
            if (sinceClientCheck >= CLIENT_CHECK_SAMPLES) {
                sinceClientCheck = 0
                if (runCatching(clientSilenced).getOrDefault(false)) p.markClientSilenced()
            }
        }
        if (p.state == SilenceProbe.State.SILENCED && !silencedReported) {
            silencedReported = true
            OtLog.w(TAG, "the recorder delivers only silence (the OS may have silenced it)")
            guarded("onSilenced") { sink.onSilenced() }
        }
    }

    /** Returns how many of the first [count] samples were stored. */
    private fun append(frame: ShortArray, count: Int): Int = synchronized(lock) {
        val room = maxSamples - size
        val take = min(count, max(room, 0))
        if (take < count && !capped) {
            capped = true
            OtLog.w(TAG, "recording cap of ${MAX_RECORDING_MS / 1000} s reached; further audio is dropped")
        }
        if (take > 0) {
            if (size + take > buffer.size) buffer = buffer.copyOf(min(max(size + take, buffer.size * 2), maxSamples))
            System.arraycopy(frame, 0, buffer, size, take)
            size += take
        }
        take
    }

    private inline fun guarded(what: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            OtLog.e(TAG, "$what callback failed", e)
        }
    }

    private companion object {
        const val TAG = "AudioCapture"
        const val RESERVE_SAMPLES = 10 * SAMPLE_RATE
        const val CLIENT_CHECK_SAMPLES = SAMPLE_RATE / 10
    }
}
