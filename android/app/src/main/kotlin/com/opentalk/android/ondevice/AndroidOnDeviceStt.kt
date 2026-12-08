package com.opentalk.android.ondevice

import android.content.Context
import com.opentalk.android.api.OnDeviceMode
import com.opentalk.android.api.OnDeviceStt
import com.opentalk.android.model.PcmAudio
import com.opentalk.android.model.SttErrorCode
import com.opentalk.android.model.SttException
import com.opentalk.android.model.Transcript

/** `SpeechRecognizer` based on-device engine, FED (API 33+) or LIVE (Package 4). */
@Suppress("unused") // P0 stub: the context is used by Package 4
class AndroidOnDeviceStt(private val context: Context) : OnDeviceStt {
    override val mode: OnDeviceMode = OnDeviceMode.UNAVAILABLE

    private fun unavailable() = SttException(SttErrorCode.NOT_CONFIGURED, "Speech recognition isn't available on this device.")

    override suspend fun transcribe(audio: PcmAudio, language: String?, hints: List<String>): Transcript = throw unavailable()

    override suspend fun startLive(language: String?, hints: List<String>, onLevel: (Float) -> Unit, onEnded: () -> Unit): Unit =
        throw unavailable()

    override suspend fun stopLive(): String = throw unavailable()
    override fun cancelLive() {}
}
