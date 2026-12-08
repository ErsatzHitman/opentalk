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

/** OpenAI `POST /v1/audio/transcriptions` (multipart, Bearer). `gpt-transcribe` also gets `keywords[]` (Package 2). */
class OpenAiProvider(http: HttpTransport) : SttProvider {
    override val id: SttProviderId = SttProviderId.OPENAI
    private val engine = OpenAiCompatEngine(http)

    override suspend fun transcribe(wav: ByteArray, opts: SttOptions, creds: SttCredentials, cfg: OtConfig): Transcript {
        val key = SttSupport.apiKey(creds, NAME)
        val model = SttSupport.modelOr(opts, DEFAULT_MODEL)
        return engine.transcribe(
            wav, opts,
            OpenAiCompatEngine.Request(
                provider = id, name = NAME, selfHosted = false, url = "$BASE/audio/transcriptions",
                auth = OpenAiCompatEngine.Auth.Bearer(key), model = model,
                promptLimit = SttPrompt.promptLimit(false, model), keywords = model.trim() == "gpt-transcribe",
            ),
        )
    }

    companion object {
        const val NAME = "OpenAI"
        const val BASE = "https://api.openai.com/v1"
        const val DEFAULT_MODEL = "gpt-4o-mini-transcribe"
    }
}
