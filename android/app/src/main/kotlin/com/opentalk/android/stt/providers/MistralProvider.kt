package com.opentalk.android.stt.providers

import com.opentalk.android.api.HttpBody
import com.opentalk.android.api.HttpTransport
import com.opentalk.android.api.SttProvider
import com.opentalk.android.model.OtConfig
import com.opentalk.android.model.SttCredentials
import com.opentalk.android.model.SttOptions
import com.opentalk.android.model.SttProviderId
import com.opentalk.android.model.Transcript
import com.opentalk.android.stt.SttErrors
import com.opentalk.android.stt.SttLimits
import com.opentalk.android.stt.SttPrompt
import com.opentalk.android.stt.SttSupport
import com.opentalk.android.stt.asString
import com.opentalk.android.stt.get

/**
 * Mistral `POST /v1/audio/transcriptions` (multipart, `x-api-key`, NOT Bearer). The dictionary is sent as repeated
 * `context_bias` tokens (comma / whitespace split, at most 100) (Package 2).
 */
class MistralProvider(private val http: HttpTransport) : SttProvider {
    override val id: SttProviderId = SttProviderId.MISTRAL

    override suspend fun transcribe(wav: ByteArray, opts: SttOptions, creds: SttCredentials, cfg: OtConfig): Transcript {
        val key = SttSupport.apiKey(creds, NAME)
        SttSupport.checkSize(NAME, false, wav.size, SttLimits.BYOK_FILE_LIMIT)
        val model = SttSupport.modelOr(opts, DEFAULT_MODEL)
        val parts = mutableListOf<HttpBody.Multipart.Part>(
            HttpBody.Multipart.Part.File("file", "audio.wav", "audio/wav", wav),
            HttpBody.Multipart.Part.Text("model", model),
        )
        SttPrompt.languageOrNull(opts.language)?.let { parts += HttpBody.Multipart.Part.Text("language", SttPrompt.baseLang(it)) }
        contextBias(opts.hints).forEach { parts += HttpBody.Multipart.Part.Text("context_bias", it) }

        val resp = SttSupport.send(
            http,
            SttSupport.post("$BASE/audio/transcriptions", mapOf("x-api-key" to key), HttpBody.Multipart(parts), SttSupport.timeoutMs(opts)),
            NAME, model, false, listOf(key),
        )
        val json = SttSupport.parseJson(resp.text, NAME, false)
        val text = json["text"].asString() ?: throw SttErrors.badResponse(NAME, false, "no `text` field", SttSupport.shape(json))
        val language = json["language"].asString()?.trim()?.takeIf { it.isNotEmpty() }
        return Transcript(text, language, id.wire, model)
    }

    companion object {
        const val NAME = "Mistral"
        const val BASE = "https://api.mistral.ai/v1"
        const val DEFAULT_MODEL = "voxtral-mini-latest"
        const val MAX_TOKENS = 100

        /** Dictionary entries split on commas, then on whitespace, first 100 tokens. */
        fun contextBias(hints: List<String>): List<String> =
            SttPrompt.splitTerms(hints).flatMap { it.split(WHITESPACE) }.filter { it.isNotEmpty() }.take(MAX_TOKENS)

        private val WHITESPACE = Regex("\\s+")
    }
}
