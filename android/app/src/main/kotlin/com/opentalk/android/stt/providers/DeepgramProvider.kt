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
 * Deepgram pre-recorded REST: `POST /v1/listen?model=..&smart_format=true&punctuate=true[&language=..][&keyterm=..]`,
 * `Authorization: Token <key>`, raw `audio/wav` body (Package 2).
 */
class DeepgramProvider(private val http: HttpTransport) : SttProvider {
    override val id: SttProviderId = SttProviderId.DEEPGRAM

    override suspend fun transcribe(wav: ByteArray, opts: SttOptions, creds: SttCredentials, cfg: OtConfig): Transcript {
        val key = SttSupport.apiKey(creds, NAME)
        SttSupport.checkSize(NAME, false, wav.size, SttLimits.BYOK_FILE_LIMIT)
        val model = SttSupport.modelOr(opts, DEFAULT_MODEL)
        val resp = SttSupport.send(
            http,
            SttSupport.post("$BASE/listen?${query(model, opts)}", mapOf("Authorization" to "Token $key"), HttpBody.Bytes("audio/wav", wav), SttSupport.timeoutMs(opts)),
            NAME, model, false, listOf(key),
        )
        val json = SttSupport.parseJson(resp.text, NAME, false)
        val channel = json["results"]["channels"][0]
        val text = channel["alternatives"][0]["transcript"].asString()
            ?: throw SttErrors.badResponse(NAME, false, "no transcript", SttSupport.shape(json))
        return Transcript(text, channel["detected_language"].asString(), id.wire, model)
    }

    companion object {
        const val NAME = "Deepgram"
        const val BASE = "https://api.deepgram.com/v1"
        const val DEFAULT_MODEL = "nova-3"

        /** `model=..&smart_format=true&punctuate=true[&language=<full code>][&keyterm=<t>...]` (`keywords` for models older than nova-3). */
        fun query(model: String, opts: SttOptions): String {
            val q = StringBuilder("model=${SttPrompt.percentEncode(model)}&smart_format=true&punctuate=true")
            SttPrompt.languageOrNull(opts.language)?.let { q.append("&language=").append(SttPrompt.percentEncode(it)) }
            val param = if (model.startsWith("nova-3")) "keyterm" else "keywords"
            SttPrompt.keyterms(opts.hints).forEach { q.append('&').append(param).append('=').append(SttPrompt.percentEncode(it)) }
            return q.toString()
        }
    }
}

