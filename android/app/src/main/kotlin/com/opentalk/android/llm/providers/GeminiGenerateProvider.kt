package com.opentalk.android.llm.providers

import com.opentalk.android.api.HttpTransport
import com.opentalk.android.llm.LlmErrors
import com.opentalk.android.llm.LlmModelRules
import com.opentalk.android.model.LlmException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Gemini `generateContent`: `POST {base}/models/{model}:generateContent` (port of desktop `providers/gemini.rs`). */
object GeminiGenerateProvider {
    /** Gemini bills thinking against `maxOutputTokens`: the text budget alone can starve a model that still thinks a little. */
    const val THINKING_HEADROOM = 1024

    fun build(call: LlmCall): BuiltRequest {
        val model = LlmModelRules.geminiModelName(call.model)
        val inlineSystem = !LlmModelRules.geminiSupportsSystemInstruction(model)
        // Gemma served through the Gemini API rejects system instructions: the prompt is inlined ahead of the transcript.
        val userText = if (inlineSystem) "${call.system}\n\n${call.user}" else call.user
        val body = buildJsonObject {
            put(
                "contents",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("role", "user")
                            put("parts", buildJsonArray { add(buildJsonObject { put("text", userText) }) })
                        },
                    )
                },
            )
            put(
                "generationConfig",
                buildJsonObject {
                    put("temperature", LlmModelRules.geminiTemperature(model))
                    put("maxOutputTokens", call.maxTokens + THINKING_HEADROOM)
                    LlmModelRules.geminiThinkingConfig(model)?.let { put("thinkingConfig", it) }
                },
            )
            if (!inlineSystem) {
                put(
                    "systemInstruction",
                    buildJsonObject { put("parts", buildJsonArray { add(buildJsonObject { put("text", call.system) }) }) },
                )
            }
        }
        return BuiltRequest(
            "${call.baseUrl}/models/$model:generateContent",
            mapOf("x-goog-api-key" to call.key),
            body,
        )
    }

    /** `candidates[0].content.parts[].text` without `thought: true` parts; a `promptFeedback.blockReason` is InvalidOutput. */
    fun parse(v: JsonObject, key: String): String {
        LlmErrors.embedded(v, key)?.let { throw LlmException(it) }
        v.at("promptFeedback", "blockReason").str()?.let { throw invalid("prompt blocked ($it)") }
        val text = StringBuilder()
        for (part in v.at("candidates", 0, "content", "parts").arrayOrEmpty()) {
            if ((part.at("thought") as? JsonPrimitive)?.content == "true") continue
            part.at("text").str()?.let(text::append)
        }
        if (text.isBlank()) throw LlmException(LlmErrors.emptyCompletion(v.at("candidates", 0, "finishReason").str()))
        return text.toString()
    }

    suspend fun complete(http: HttpTransport, call: LlmCall): String =
        parse(postJson(http, build(call), call.key, call.timeoutMs), call.key)
}
