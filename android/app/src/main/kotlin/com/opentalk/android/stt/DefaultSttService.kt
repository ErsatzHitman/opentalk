package com.opentalk.android.stt

import com.opentalk.android.api.HttpTransport
import com.opentalk.android.api.SecretStore
import com.opentalk.android.api.SttService
import com.opentalk.android.api.TextCore
import com.opentalk.android.model.OtConfig
import com.opentalk.android.model.PcmAudio
import com.opentalk.android.model.SttErrorCode
import com.opentalk.android.model.SttException
import com.opentalk.android.model.Transcript

/** Dispatch: caps, streaming-only check, echo filter, key lookup (Package 2). */
@Suppress("unused") // P0 stub: the collaborators are used by Package 2
class DefaultSttService(
    private val http: HttpTransport,
    private val secrets: SecretStore,
    private val core: TextCore,
) : SttService {
    private fun unavailable() = SttException(SttErrorCode.NOT_CONFIGURED, "Speech-to-text is not available in this build yet.")

    override suspend fun transcribe(audio: PcmAudio, cfg: OtConfig): Transcript = throw unavailable()
    override fun preflight(cfg: OtConfig): SttException? = unavailable()
    override fun prewarm(cfg: OtConfig) {}
    override suspend fun testSample(cfg: OtConfig, sampleWav: ByteArray): Transcript = throw unavailable()
}
