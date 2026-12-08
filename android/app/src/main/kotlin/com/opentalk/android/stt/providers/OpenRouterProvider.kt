package com.opentalk.android.stt.providers

import com.opentalk.android.api.HttpTransport
import com.opentalk.android.api.SttProvider
import com.opentalk.android.model.OtConfig
import com.opentalk.android.model.SttCredentials
import com.opentalk.android.model.SttException
import com.opentalk.android.model.SttOptions
import com.opentalk.android.model.SttProviderId
import com.opentalk.android.model.Transcript
import com.opentalk.android.stt.SttErrors
import com.opentalk.android.stt.SttLimits
import com.opentalk.android.stt.SttPrompt
import com.opentalk.android.stt.SttSupport
import com.opentalk.android.stt.asArray
import com.opentalk.android.stt.asString
import com.opentalk.android.stt.get
import java.util.Base64
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * OpenRouter: an audio-capable chat model used as a transcriber. `POST /api/v1/chat/completions` with the recording as
 * an `input_audio` part; the system prompt asks for a verbatim transcript and carries the language hint and dictionary
 * (Package 2).
 */
class OpenRouterProvider(private val http: HttpTransport) : SttProvider {
    override val id: SttProviderId = SttProviderId.OPENROUTER

    override suspend fun transcribe(wav: ByteArray, opts: SttOptions, creds: SttCredentials, cfg: OtConfig): Transcript {
        val key = SttSupport.apiKey(creds, NAME)
        SttSupport.checkSize(NAME, false, wav.size, SttLimits.INLINE_AUDIO_LIMIT)
        val model = SttSupport.modelOr(opts, DEFAULT_MODEL)
        val headers = mapOf("Authorization" to "Bearer $key", "HTTP-Referer" to REFERER, "X-Title" to "OpenTalk")
        val resp = SttSupport.send(
            http,
            SttSupport.post("$BASE/chat/completions", headers, SttSupport.jsonBody(requestBody(model, wav, opts)), SttSupport.timeoutMs(opts)),
            NAME, model, false, listOf(key),
        )
        val json = SttSupport.parseJson(resp.text, NAME, false)
        return Transcript(parseText(json, listOf(key)), null, id.wire, model)
    }

    companion object {
        const val NAME = "OpenRouter"
        const val BASE = "https://openrouter.ai/api/v1"
        const val DEFAULT_MODEL = "google/gemini-3.5-flash-lite"
        const val REFERER = "https://github.com/ErsatzHitman/opentalk"
        const val MAX_VOCAB_CHARS = 4000

        fun systemPrompt(opts: SttOptions): String {
            val sb = StringBuilder(
                "You are a verbatim speech-to-text engine. Transcribe the audio exactly as spoken, in the language spoken; never translate. " +
                    "Reply with the transcript text only: no preamble, no quotation marks, no markdown, no timestamps, no speaker labels, no commentary. " +
                    "Use natural punctuation and capitalisation. If there is no intelligible speech, reply with nothing.",
            )
            SttPrompt.languageOrNull(opts.language)?.let {
                sb.append(" The speaker is speaking the language with ISO 639-1 code \"${SttPrompt.baseLang(it)}\".")
            }
            val vocab = SttPrompt.joinPrompt(opts.hints, MAX_VOCAB_CHARS)
            if (vocab.isNotEmpty()) sb.append(" Spell these names and terms exactly as written when they are spoken: $vocab.")
            return sb.toString()
        }

        fun requestBody(model: String, wav: ByteArray, opts: SttOptions) = buildJsonObject {
            put("model", model)
            put("temperature", 0)
            put(
                "messages",
                buildJsonArray {
                    add(buildJsonObject { put("role", "system"); put("content", systemPrompt(opts)) })
                    add(
                        buildJsonObject {
                            put("role", "user")
                            put(
                                "content",
                                buildJsonArray {
                                    add(buildJsonObject { put("type", "text"); put("text", "Transcribe this audio.") })
                                    add(
                                        buildJsonObject {
                                            put("type", "input_audio")
                                            put(
                                                "input_audio",
                                                buildJsonObject {
                                                    put("data", Base64.getEncoder().encodeToString(wav))
                                                    put("format", "wav")
                                                },
                                            )
                                        },
                                    )
                                },
                            )
                        },
                    )
                },
            )
        }

        /** Embedded `error` first (it can come with HTTP 200), then `choices[0].message.content` cleaned by [OpenRouterTranscript]. */
        fun parseText(json: JsonElement, secrets: List<String>): String {
            val err = json["error"]
            if (err != null && err !is JsonNull) {
                val code = (err["code"] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toIntOrNull()
                val status = code?.takeIf { it in 400..599 } ?: 502
                val msg = err["message"].asString().orEmpty()
                val e = SttErrors.classify(NAME, null, false, status, "$msg $json", secrets)
                throw SttException(e.code, e.userMessage, "HTTP $status in body: ${SttErrors.redact(msg, secrets)}", status)
            }
            val choice = json["choices"][0]
            val text = when (val content = choice["message"]["content"]) {
                is JsonPrimitive -> if (content is JsonNull) "" else content.asString() ?: throw bad(json)
                is JsonArray -> content.mapNotNull { it["text"].asString() }.joinToString("")
                else -> if (choice != null) "" else throw bad(json)
            }
            return OpenRouterTranscript.clean(text)
        }

        private fun bad(json: JsonElement) = SttErrors.badResponse(NAME, false, "no choices[0].message.content", SttSupport.shape(json))
    }
}
