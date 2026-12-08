package com.opentalk.android.api

import com.opentalk.android.model.CapturedAudio
import com.opentalk.android.model.PcmAudio
import com.opentalk.android.model.START_TIMEOUT_MS
import com.opentalk.android.model.TRIM_PAD_MS
import com.opentalk.android.model.VadStats

interface CaptureSink {
    fun onLevel(level: Float)
    fun onPcm(frame: ShortArray, count: Int) {}

    /**
     * Called at most once, from the capture thread, when the first SILENCE_PROBE_MS after the leading discard are
     * all zero or AudioRecordingConfiguration.isClientSilenced() (API 29) is true.
     */
    fun onSilenced() {}
}

enum class CaptureFailure { START_FAILED, TIMEOUT, SILENCED, NO_PERMISSION }

class CaptureException(val failure: CaptureFailure, message: String) : Exception(message)

interface AudioCapture {
    val isActive: Boolean

    /**
     * Returns once the recorder is delivering audio. The IMPLEMENTATION enforces [timeoutMs] on a helper thread (a
     * blocking AudioRecord.startRecording cannot be interrupted by a coroutine timeout): on timeout it throws
     * CaptureException(TIMEOUT) and a recorder that arrives late is stopped and released by the helper (port of
     * desktop `start_with_timeout`). Throws [CaptureException].
     */
    suspend fun start(deviceId: Int?, discardLeadingMs: Long, sink: CaptureSink, timeoutMs: Long = START_TIMEOUT_MS)

    /** Idempotent; returns what was captured. */
    suspend fun stop(): CapturedAudio

    /** Discard, release the mic. */
    fun cancel()
}

interface VadAnalyzer {
    fun analyze(pcm: ShortArray): VadStats
    fun trim(pcm: PcmAudio, padMs: Long = TRIM_PAD_MS): PcmAudio
}

interface CuePlayer {
    val startDurationMs: Long
    fun playStart()
    fun playStop()
    fun release()
}

/** No-op when disabled in prefs. */
interface Haptics {
    fun start()
    fun stop()
    fun cancel()
    fun error()
}

/** AUDIOFOCUS_GAIN_TRANSIENT; abandon on release. */
interface MediaFocus {
    fun acquire(): Boolean
    fun release()
}
