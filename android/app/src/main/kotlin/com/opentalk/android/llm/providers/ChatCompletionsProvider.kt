package com.opentalk.android.llm.providers

import com.opentalk.android.api.HttpTransport
import com.opentalk.android.llm.LlmErrors
import com.opentalk.android.llm.LlmModelRules
import com.opentalk.android.model.LlmException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** OpenAI-compatible Chat Completions (Groq, OpenRouter, Custom): `POST {base}/chat/completions` (port of `providers/chat.rs`). */
object ChatCompletionsProvider {
    const val OPENROUTER_REFERER = "https://github.com/ErsatzHitman/opentalk"
    const val OPENROUTER_TITLE = "OpenTalk"

    /** Reasoning-capable models (gpt-oss, Qwen3, the :free thinking models) spend the budget on thinking too. */
    const val MIN_MAX_TOKENS = 1024

    /** `{base}/chat/completions`; a base that already ends with it is kept. */
    fun endpoint(baseUrl: String): String {
        val b = baseUrl.trimEnd('/')
        return if (b.endsWith("/chat/completions")) b else "$b/chat/completions"
    }

    fun build(call: LlmCall): BuiltRequest {
        val body = buildJsonObject {
            put("model", call.model)
            put("messages", chatMessages(call.system, call.user))
            put("max_tokens", maxOf(call.maxTokens, MIN_MAX_TOKENS))
            if (!LlmModelRules.openaiRejectsTemperature(call.model)) put("temperature", 0)
            if ("gpt-oss" in call.model.lowercase()) {
                // gpt-oss thinks by default and cannot switch it off: ask for the least it allows.
                put("reasoning_effort", "low")
            } else if (call.openRouter) {
                // Without OpenRouter's reasoning toggle, thinking models spend the whole budget on reasoning or leak it
                // into the answer. Models without reasoning support ignore the field.
                put("reasoning", buildJsonObject { put("enabled", false) })
            }
        }
        val headers = linkedMapOf<String, String>()
        if (call.key.isNotEmpty()) headers["Authorization"] = "Bearer ${call.key}"
        if (call.openRouter) {
            headers["HTTP-Referer"] = OPENROUTER_REFERER
            headers["X-Title"] = OPENROUTER_TITLE
        }
        return BuiltRequest(endpoint(call.baseUrl), headers, body)
    }

    /** `choices[0].message.content` (string or `text` parts); an embedded `error` counts only when there is no `choices`. */
    fun parse(v: JsonObject, key: String): String {
        if (v["choices"] == null) LlmErrors.embedded(v, key)?.let { throw LlmException(it) }
        val text = chatChoiceText(v)
        if (text.isBlank()) throw LlmException(LlmErrors.emptyCompletion(v.at("choices", 0, "finish_reason").str()))
        return text
    }

    suspend fun complete(http: HttpTransport, call: LlmCall): String =
        parse(postJson(http, build(call), call.key, call.timeoutMs), call.key)
}
