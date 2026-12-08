package com.opentalk.android.llm.providers

import com.opentalk.android.api.HttpTransport
import com.opentalk.android.llm.LlmErrors
import com.opentalk.android.llm.LlmModelRules
import com.opentalk.android.model.LlmException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** OpenAI Responses API: `POST {base}/responses` (port of desktop `providers/openai.rs`). */
object OpenAiResponsesProvider {
    fun build(call: LlmCall): BuiltRequest {
        val body = buildJsonObject {
            put("model", call.model)
            put("input", chatMessages(call.system, call.user))
            put("max_output_tokens", call.maxTokens)
            put("store", false)
            if (!LlmModelRules.openaiRejectsTemperature(call.model)) put("temperature", 0)
            LlmModelRules.openaiReasoningEffort(call.model)?.let { effort ->
                put("reasoning", buildJsonObject { put("effort", effort) })
            }
        }
        return BuiltRequest("${call.baseUrl}/responses", mapOf("Authorization" to "Bearer ${call.key}"), body)
    }

    /** `output_text` when non-blank, else the `output[].content[].text` of items whose type is absent or `message`. */
    fun parse(v: JsonObject, key: String): String {
        LlmErrors.embedded(v, key)?.let { throw LlmException(it) }
        v["output_text"].str()?.takeIf { it.isNotBlank() }?.let { return it }
        val text = StringBuilder()
        for (item in v["output"].arrayOrEmpty()) {
            val type = item.at("type").str()
            if (type != null && type != "message") continue
            for (part in item.at("content").arrayOrEmpty()) {
                part.at("text").str()?.let(text::append)
            }
        }
        if (text.isBlank()) {
            throw LlmException(LlmErrors.emptyCompletion(v.at("incomplete_details", "reason").str()))
        }
        return text.toString()
    }

    suspend fun complete(http: HttpTransport, call: LlmCall): String =
        parse(postJson(http, build(call), call.key, call.timeoutMs), call.key)
}

