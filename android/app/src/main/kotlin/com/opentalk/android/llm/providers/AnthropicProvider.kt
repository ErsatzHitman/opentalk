package com.opentalk.android.llm.providers

import com.opentalk.android.api.HttpTransport
import com.opentalk.android.llm.LlmErrors
import com.opentalk.android.llm.LlmModelRules
import com.opentalk.android.model.LlmException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Anthropic Messages API: `POST {base}/messages` (port of desktop `providers/anthropic.rs`). */
object AnthropicProvider {
    const val ANTHROPIC_VERSION = "2023-06-01"

    fun build(call: LlmCall): BuiltRequest {
        val body = buildJsonObject {
            put("model", call.model)
            put("max_tokens", call.maxTokens)
            put("system", call.system)
            put(
                "messages",
                buildJsonArray { add(buildJsonObject { put("role", "user"); put("content", call.user) }) },
            )
            if (!LlmModelRules.anthropicRejectsTemperature(call.model)) put("temperature", 0)
        }
        return BuiltRequest(
            "${call.baseUrl}/messages",
            linkedMapOf("x-api-key" to call.key, "anthropic-version" to ANTHROPIC_VERSION),
            body,
        )
    }

    /** Concatenation of the `content[]` blocks with `type == "text"`; a body with `type == "error"` is an embedded error. */
    fun parse(v: JsonObject, key: String): String {
        if (v["type"].str() == "error") {
            val e = LlmErrors.embedded(v, key) ?: LlmErrors.http(502, v.toString(), key)
            throw LlmException(e)
        }
        val text = StringBuilder()
        for (block in v["content"].arrayOrEmpty()) {
            if (block.at("type").str() == "text") block.at("text").str()?.let(text::append)
        }
        if (text.isBlank()) throw LlmException(LlmErrors.emptyCompletion(v["stop_reason"].str()))
        return text.toString()
    }

    suspend fun complete(http: HttpTransport, call: LlmCall): String =
        parse(postJson(http, build(call), call.key, call.timeoutMs), call.key)
}

