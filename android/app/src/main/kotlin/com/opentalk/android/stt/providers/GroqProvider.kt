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

/** Groq: OpenAI-compatible multipart; prompt budget 890 characters, no keywords (Package 2). */
class GroqProvider(http: HttpTransport) : SttProvider {
    override val id: SttProviderId = SttProviderId.GROQ
    private val engine = OpenAiCompatEngine(http)

    override suspend fun transcribe(wav: ByteArray, opts: SttOptions, creds: SttCredentials, cfg: OtConfig): Transcript {
        val key = SttSupport.apiKey(creds, NAME)
        return engine.transcribe(
            wav, opts,
            OpenAiCompatEngine.Request(
                provider = id, name = NAME, selfHosted = false, url = "$BASE/audio/transcriptions",
                auth = OpenAiCompatEngine.Auth.Bearer(key), model = SttSupport.modelOr(opts, DEFAULT_MODEL),
                promptLimit = SttPrompt.promptLimit(true, ""), keywords = false,
            ),
        )
    }

    companion object {
        const val NAME = "Groq"
        const val BASE = "https://api.groq.com/openai/v1"
        const val DEFAULT_MODEL = "whisper-large-v3-turbo"
    }
}
