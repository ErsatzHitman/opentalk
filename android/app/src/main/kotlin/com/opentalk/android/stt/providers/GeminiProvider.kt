package com.opentalk.android.stt.providers

import com.opentalk.android.api.HttpTransport
import com.opentalk.android.api.SttProvider
import com.opentalk.android.model.OtConfig
import com.opentalk.android.model.SttCredentials
import com.opentalk.android.model.SttErrorCode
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Gemini Interactions API: `POST /v1beta/interactions`, JSON with inline base64 audio, `x-goog-api-key` (Package 2). */
class GeminiProvider(private val http: HttpTransport) : SttProvider {
    override val id: SttProviderId = SttProviderId.GEMINI

    override suspend fun transcribe(wav: ByteArray, opts: SttOptions, creds: SttCredentials, cfg: OtConfig): Transcript {
        val key = SttSupport.apiKey(creds, NAME)
        SttSupport.checkSize(NAME, false, wav.size, SttLimits.INLINE_AUDIO_LIMIT)
        val model = SttSupport.modelOr(opts, DEFAULT_MODEL)
        val resp = SttSupport.send(
            http,
            SttSupport.post(
                "$BASE/interactions", mapOf("x-goog-api-key" to key),
                SttSupport.jsonBody(requestBody(model, wav, opts)), SttSupport.timeoutMs(opts),
            ),
            NAME, model, false, listOf(key),
        )
        val json = SttSupport.parseJson(resp.text, NAME, false)
        return Transcript(parseText(json, listOf(key)), null, id.wire, model)
    }

    companion object {
        const val NAME = "Gemini"
        const val BASE = "https://generativelanguage.googleapis.com/v1beta"
        const val DEFAULT_MODEL = "gemini-3.5-transcribe"

        /** `generation_config` is omitted when there is neither a language nor a vocabulary. */
        fun requestBody(model: String, wav: ByteArray, opts: SttOptions): JsonObject {
            val language = SttPrompt.languageOrNull(opts.language)?.let { SttPrompt.baseLang(it) }
            val vocab = opts.hints.map { it.trim() }.filter { it.isNotEmpty() }
            return buildJsonObject {
                put("model", model)
                put(
                    "input",
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put("type", "audio")
                                put("data", Base64.getEncoder().encodeToString(wav))
                                put("mime_type", "audio/wav")
                            },
                        )
                    },
                )
                if (language != null || vocab.isNotEmpty()) {
                    put(
                        "generation_config",
                        buildJsonObject {
                            put(
                                "transcription_config",
                                buildJsonObject {
                                    if (language != null) put("language_codes", buildJsonArray { add(JsonPrimitive(language)) })
                                    if (vocab.isNotEmpty()) put("custom_vocabulary", buildJsonArray { vocab.forEach { add(JsonPrimitive(it)) } })
                                },
                            )
                        },
                    )
                }
            }
        }

        /**
         * `output_text` when non-blank, else the `text` parts of `steps[].content[]` joined with a space. Anything but a
         * `completed` status is a failure, never a (possibly truncated) transcript.
         */
        fun parseText(json: JsonElement, secrets: List<String>): String {
            val status = json["status"].asString()?.takeIf { it.isNotEmpty() && it != "completed" }
            if (status != null) {
                val detail = json["error"]["message"].asString()
                val message = if (detail != null) "Gemini transcription failed: $detail" else "Gemini transcription did not complete (status: $status)"
                throw SttException(SttErrorCode.OTHER, SttErrors.redact(message, secrets), "status $status")
            }
            json["output_text"].asString()?.takeIf { it.isNotBlank() }?.let { return it }
            val steps: JsonArray = json["steps"].asArray() ?: return ""
            return steps.flatMap { step -> step["content"].asArray().orEmpty() }
                .filter { it["type"].asString() == "text" }
                .mapNotNull { it["text"].asString() }
                .joinToString(" ")
        }
    }
}
