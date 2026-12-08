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
 * xAI `POST /v1/stt` (multipart, Bearer). The API takes no `model`; `language` + `format=true` are sent only for
 * languages xAI supports; the dictionary goes out as repeated `keyterm` fields (Package 2).
 */
class XaiProvider(private val http: HttpTransport) : SttProvider {
    override val id: SttProviderId = SttProviderId.XAI

    override suspend fun transcribe(wav: ByteArray, opts: SttOptions, creds: SttCredentials, cfg: OtConfig): Transcript {
        val key = SttSupport.apiKey(creds, NAME)
        SttSupport.checkSize(NAME, false, wav.size, SttLimits.BYOK_FILE_LIMIT)
        val parts = mutableListOf<HttpBody.Multipart.Part>(HttpBody.Multipart.Part.File("file", "audio.wav", "audio/wav", wav))
        SttPrompt.languageOrNull(opts.language)?.let { SttPrompt.baseLang(it) }?.takeIf { it in LANGUAGES }?.let {
            parts += HttpBody.Multipart.Part.Text("language", it)
            parts += HttpBody.Multipart.Part.Text("format", "true")
        }
        SttPrompt.keyterms(opts.hints).forEach { parts += HttpBody.Multipart.Part.Text("keyterm", it) }

        val resp = SttSupport.send(
            http,
            SttSupport.post("$BASE/stt", mapOf("Authorization" to "Bearer $key"), HttpBody.Multipart(parts), SttSupport.timeoutMs(opts)),
            NAME, null, false, listOf(key),
        )
        val json = SttSupport.parseJson(resp.text, NAME, false)
        val text = json["text"].asString() ?: throw SttErrors.badResponse(NAME, false, "no `text` field", SttSupport.shape(json))
        val language = json["language"].asString()?.trim()?.takeIf { it.isNotEmpty() }
        return Transcript(text, language, id.wire, SttSupport.modelOr(opts, DEFAULT_MODEL))
    }

    companion object {
        const val NAME = "xAI"
        const val BASE = "https://api.x.ai/v1"
        const val DEFAULT_MODEL = "grok-stt"

        /** Languages with inverse text normalisation. */
        val LANGUAGES: Set<String> = setOf(
            "ar", "cs", "da", "de", "en", "es", "fa", "fil", "fr", "hi", "id", "it", "ja", "ko", "mk", "ms", "nl", "pl", "pt", "ro",
            "ru", "sv", "th", "tr", "vi",
        )
    }
}
