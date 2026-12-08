package com.opentalk.android.audio

import android.content.Context
import com.opentalk.android.api.AudioCapture
import com.opentalk.android.api.CaptureException
import com.opentalk.android.api.CaptureFailure
import com.opentalk.android.api.CaptureSink
import com.opentalk.android.model.CapturedAudio
import com.opentalk.android.model.PcmAudio

/** `AudioRecord` capture with start timeout, 16 kHz fallback and silence probe (Package 4). */
@Suppress("unused") // P0 stub: the context is used by Package 4
class AudioRecordCapture(private val context: Context) : AudioCapture {
    override val isActive: Boolean = false

    override suspend fun start(deviceId: Int?, discardLeadingMs: Long, sink: CaptureSink, timeoutMs: Long): Unit =
        throw CaptureException(CaptureFailure.START_FAILED, "audio capture is not implemented yet")

    override suspend fun stop(): CapturedAudio = CapturedAudio(PcmAudio(ShortArray(0)), deviceLost = false)

    override fun cancel() {}
}
