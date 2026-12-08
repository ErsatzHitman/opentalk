package com.opentalk.android.stt.providers

import com.opentalk.android.api.HttpTransport
import com.opentalk.android.api.SttProvider
import com.opentalk.android.model.OtConfig
import com.opentalk.android.model.SttCredentials
import com.opentalk.android.model.SttOptions
import com.opentalk.android.model.SttProviderId
import com.opentalk.android.model.Transcript
import com.opentalk.android.stt.SttPrompt
import com.opentalk.android.stt.SttSupport

/** Tinfoil: the OpenAI engine over plain HTTPS (no enclave attestation) (Package 2). */
class TinfoilProvider(http: HttpTransport) : SttProvider {
    override val id: SttProviderId = SttProviderId.TINFOIL
    private val engine = OpenAiCompatEngine(http)

    override suspend fun transcribe(wav: ByteArray, opts: SttOptions, creds: SttCredentials, cfg: OtConfig): Transcript {
        val key = SttSupport.apiKey(creds, NAME)
        val model = SttSupport.modelOr(opts, DEFAULT_MODEL)
        return engine.transcribe(
            wav, opts,
            OpenAiCompatEngine.Request(
                provider = id, name = NAME, selfHosted = false, url = "$BASE/audio/transcriptions",
                auth = OpenAiCompatEngine.Auth.Bearer(key), model = model,
                promptLimit = SttPrompt.promptLimit(false, model), keywords = false,
            ),
        )
    }

    companion object {
        const val NAME = "Tinfoil"
        const val BASE = "https://inference.tinfoil.sh/v1"
        const val DEFAULT_MODEL = "voxtral-small-24b"
    }
}
