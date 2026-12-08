package com.opentalk.android.audio

import android.content.Context
import android.content.pm.ApplicationInfo
import com.opentalk.android.api.AudioCapture
import com.opentalk.android.api.CaptureException
import com.opentalk.android.api.CaptureFailure
import com.opentalk.android.api.CaptureSink
import com.opentalk.android.model.CapturedAudio
import com.opentalk.android.model.PcmAudio
import com.opentalk.android.model.SAMPLE_RATE
import com.opentalk.android.util.OtLog
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.LockSupport
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

/**
 * `AudioRecord` capture (PLAN 9). The hardware sits behind the [AudioSource] seam; this class owns the decisions:
 *
 *  - [start] enforces its own deadline through [StartGate] (a blocking `startRecording` cannot be interrupted by a
 *    coroutine); a recorder that arrives late is stopped and released on the helper thread;
 *  - it asks for 16 kHz and falls back to 48000 / 44100 / 32000 Hz, converting with [Resampler];
 *  - the reader thread (`audio-capture`, URGENT_AUDIO priority) feeds a [CapturePipeline] (resample, leading discard,
 *    level meter, silence probe, 5 minute RAM buffer);
 *  - a dead device keeps what was captured ([CapturedAudio.deviceLost]).
 *
 * Nothing is written to disk. Debug builds read `filesDir/inject.wav` instead of the microphone when it exists.
 */
class AudioRecordCapture internal constructor(
    private val factory: AudioSourceFactory,
    private val rates: IntArray = FALLBACK_RATES,
    private val prioritize: () -> Unit = ::raiseAudioPriority,
) : AudioCapture {
    constructor(context: Context) : this(DefaultSourceFactory(context.applicationContext))

    private val lock = Any()
    private var session: Session? = null
    private var pendingGate: StartGate<Opened>? = null
    private var startCancelled = false
    private var lastResult: CapturedAudio? = null

    override val isActive: Boolean get() = synchronized(lock) { session }?.isLive == true

    override suspend fun start(deviceId: Int?, discardLeadingMs: Long, sink: CaptureSink, timeoutMs: Long) {
        cancel() // a recorder left over from an earlier run must not keep the mic
        val gate = StartGate(timeoutMs, { openAndPrime(deviceId) }, { it.shutdown() })
        synchronized(lock) {
            pendingGate = gate
            startCancelled = false
        }
        val opened = try {
            runInterruptible(Dispatchers.IO) { gate.run() }
        } catch (e: StartAbandonedException) {
            return // cancel() ran while the microphone was opening; nothing is left running
        } catch (e: StartTimeoutException) {
            OtLog.w(TAG, "microphone did not start within ${timeoutMs} ms")
            throw CaptureException(CaptureFailure.TIMEOUT, e.message ?: "microphone did not start")
        } catch (e: CancellationException) {
            throw e
        } catch (e: CaptureException) {
            throw e
        } catch (e: SecurityException) {
            throw CaptureException(CaptureFailure.NO_PERMISSION, "microphone permission is not granted")
        } catch (e: Exception) {
            OtLog.w(TAG, "microphone start failed", e)
            throw CaptureException(CaptureFailure.START_FAILED, "microphone start failed: ${e.javaClass.simpleName}")
        } finally {
            synchronized(lock) { if (pendingGate === gate) pendingGate = null }
        }
        val s = synchronized(lock) {
            if (startCancelled) {
                null
            } else {
                Session(opened, discardLeadingMs, sink).also {
                    session = it
                    lastResult = null
                }
            }
        }
        if (s == null) {
            opened.shutdown()
            return
        }
        s.launch()
    }

    override suspend fun stop(): CapturedAudio = withContext(Dispatchers.IO) {
        val s = synchronized(lock) { session }
        if (s == null) {
            synchronized(lock) { lastResult } ?: EMPTY
        } else {
            val r = s.stopAndCollect()
            synchronized(lock) {
                if (session === s) {
                    session = null
                    lastResult = r
                }
            }
            r
        }
    }

    override fun cancel() {
        val s: Session?
        val gate: StartGate<Opened>?
        synchronized(lock) {
            s = session
            session = null
            gate = pendingGate
            startCancelled = true
            lastResult = null
        }
        gate?.abandon()
        if (s != null) discardAsync(s)
    }

    /** Stops a recorder nobody wants any more, off the caller's thread (stopping waits for the reader). */
    private fun discardAsync(s: Session) {
        try {
            Thread({ s.cancelAndRelease() }, "rec-discard").start()
        } catch (t: Throwable) {
            OtLog.w(TAG, "cannot spawn a thread to stop the recorder", t)
            s.cancelAndRelease()
        }
    }

    /** Runs on the `rec-open` helper: open at the first rate that works, start, and wait for the first audio. */
    private fun openAndPrime(deviceId: Int?): Opened {
        for (rate in rates) {
            val source = factory.open(rate, deviceId) ?: continue // SecurityException propagates
            val opened = try {
                source.start()
                val buf = ShortArray(chunkSamples(source.sampleRate))
                var n = source.read(buf, 0, buf.size)
                var idle = 0
                while (n == 0 && idle++ < MAX_IDLE_READS) n = source.read(buf, 0, buf.size)
                if (n <= 0) throw CaptureException(CaptureFailure.START_FAILED, "the recorder delivered no audio (read=$n)")
                Opened(source, buf, n, rate)
            } catch (t: Throwable) {
                quietly { source.stop() }
                quietly { source.release() }
                throw t
            }
            if (rate != SAMPLE_RATE) OtLog.i(TAG, "microphone opened at $rate Hz (16 kHz was refused)")
            return opened
        }
        throw CaptureException(CaptureFailure.START_FAILED, "no audio recorder could be created")
    }

    /** A started source plus the first chunk it delivered. [shutdown] is idempotent: exactly one stop + release. */
    private class Opened(val source: AudioSource, val first: ShortArray, val firstCount: Int, val requestedRate: Int) {
        private val done = AtomicBoolean(false)
        fun shutdown() {
            if (!done.compareAndSet(false, true)) return
            quietly { source.stop() }
            quietly { source.release() }
        }
    }

    private inner class Session(private val opened: Opened, discardLeadingMs: Long, sink: CaptureSink) {
        private val source = opened.source
        private val pipeline = CapturePipeline(
            sourceRate = source.sampleRate,
            discardLeadingMs = discardLeadingMs,
            sink = sink,
            probeEnabled = source.silenceProbeApplies,
            clientSilenced = source::isClientSilenced,
        )
        private val thread = Thread({ readLoop() }, "audio-capture")

        @Volatile
        private var stopRequested = false

        @Volatile
        private var lost = false
        private var result: CapturedAudio? = null

        val isLive: Boolean get() = thread.isAlive && !stopRequested

        fun launch() {
            thread.isDaemon = true
            thread.start()
        }

        private fun readLoop() {
            quietly(prioritize)
            val buf = ShortArray(chunkSamples(source.sampleRate))
            try {
                pipeline.feed(opened.first, opened.firstCount)
                var idle = 0
                while (!stopRequested) {
                    val n = source.read(buf, 0, buf.size)
                    if (stopRequested) break
                    when {
                        n > 0 -> {
                            idle = 0
                            pipeline.feed(buf, n)
                        }
                        n < 0 -> {
                            lost = true
                            OtLog.w(TAG, "recorder read failed ($n); keeping the audio captured so far")
                            break
                        }
                        else -> {
                            // nothing available: yield instead of spinning, and give up after ~3 s of nothing
                            if (++idle > MAX_IDLE_READS) {
                                lost = true
                                OtLog.w(TAG, "recorder stopped delivering audio; keeping what was captured")
                                break
                            }
                            LockSupport.parkNanos(IDLE_PARK_NANOS)
                        }
                    }
                }
            } catch (t: Throwable) {
                lost = true
                OtLog.e(TAG, "capture loop failed", t)
            } finally {
                quietly { pipeline.finish() }
            }
        }

        @Synchronized
        fun stopAndCollect(): CapturedAudio {
            result?.let { return it }
            haltReader()
            val r = CapturedAudio(PcmAudio(pipeline.snapshot()), deviceLost = lost)
            opened.shutdown()
            result = r
            return r
        }

        @Synchronized
        fun cancelAndRelease() {
            haltReader()
            opened.shutdown()
            pipeline.clear()
            result = CapturedAudio(PcmAudio(ShortArray(0)), deviceLost = false)
        }

        /** Unblocks the pending read and waits (bounded) for the reader to flush its tail. */
        private fun haltReader() {
            stopRequested = true
            quietly { source.stop() }
            if (thread.state != Thread.State.NEW) {
                try {
                    thread.join(JOIN_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
                if (thread.isAlive) OtLog.w(TAG, "the capture thread did not end within $JOIN_MS ms")
            }
        }
    }

    /** Production factory: the injected WAV in a debuggable build when `filesDir/inject.wav` exists, else the mic. */
    private class DefaultSourceFactory(private val ctx: Context) : AudioSourceFactory {
        private val mic = AudioRecordSource.Factory(ctx)

        override fun open(rate: Int, deviceId: Int?): AudioSource? {
            val debuggable = (ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
            if (debuggable) {
                val file = File(ctx.filesDir, WavFileAudioSource.FILE_NAME)
                if (file.isFile) {
                    try {
                        val src = WavFileAudioSource.fromFile(file)
                        OtLog.i(TAG, "injecting ${file.name} (${src.clipMs} ms) instead of the microphone")
                        return src
                    } catch (e: Exception) {
                        OtLog.w(TAG, "cannot use ${file.name} for injection; using the microphone", e)
                    }
                }
            }
            return mic.open(rate, deviceId)
        }
    }

    companion object {
        private const val TAG = "AudioCapture"

        /** 16 kHz first (no conversion), then the usual hardware rates (PLAN 9 "16 kHz fallback"). */
        val FALLBACK_RATES: IntArray = intArrayOf(SAMPLE_RATE, 48_000, 44_100, 32_000)

        private const val JOIN_MS = 2_000L
        private const val MAX_IDLE_READS = 1_500
        private const val IDLE_PARK_NANOS = 2_000_000L
        private val EMPTY = CapturedAudio(PcmAudio(ShortArray(0)), deviceLost = false)

        /** 20 ms of audio at [rate]. */
        internal fun chunkSamples(rate: Int): Int = maxOf(rate / 50, 1)

        private fun raiseAudioPriority() {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
        }

        private inline fun quietly(block: () -> Unit) {
            try {
                block()
            } catch (_: Throwable) {
                // a recorder that refuses to stop has nowhere to report to
            }
        }
    }
}
