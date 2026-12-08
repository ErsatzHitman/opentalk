package com.opentalk.android.llm.providers

import com.opentalk.android.api.HttpBody
import com.opentalk.android.api.HttpException
import com.opentalk.android.api.HttpRequest
import com.opentalk.android.api.HttpResponse
import com.opentalk.android.api.HttpTransport
import com.opentalk.android.llm.LlmErrors
import com.opentalk.android.model.LlmError
import com.opentalk.android.model.LlmException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Everything a provider needs for one completion (desktop `providers::Req`). */
data class LlmCall(
    /** Resolved API base without a trailing slash, e.g. `https://api.openai.com/v1`. */
    val baseUrl: String,
    val model: String,
    /** Empty only for Custom servers that run without a key. */
    val key: String,
    val system: String,
    val user: String,
    /** Output token budget, see [com.opentalk.android.llm.LlmModelRules.maxTokens]. */
    val maxTokens: Int,
    val timeoutMs: Long,
    /** OpenRouter extras and the `reasoning` toggle apply only to it. */
    val openRouter: Boolean = false,
)

/** A fully built HTTP request: URL, headers (insertion ordered) and the JSON body. */
class BuiltRequest(val url: String, val headers: Map<String, String>, val body: JsonObject)

internal fun JsonElement?.str(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

/** Walks object keys (String) and array indexes (Int); null when anything on the way is missing or of another type. */
internal fun JsonElement?.at(vararg path: Any): JsonElement? {
    var cur: JsonElement? = this
    for (seg in path) {
        cur = when (seg) {
            is String -> (cur as? JsonObject)?.get(seg)
            is Int -> (cur as? JsonArray)?.getOrNull(seg)
            else -> null
        }
        if (cur == null) return null
    }
    return cur
}

/** `[{"role":"system","content":SYS},{"role":"user","content":USER}]`. */
internal fun chatMessages(system: String, user: String): JsonArray = buildJsonArray {
    add(buildJsonObject { put("role", "system"); put("content", system) })
    add(buildJsonObject { put("role", "user"); put("content", user) })
}

/** `choices[0].message.content` as a string or the concatenated `text` parts (some gateways return parts). */
internal fun chatChoiceText(v: JsonElement): String = when (val content = v.at("choices", 0, "message", "content")) {
    is JsonPrimitive -> content.str().orEmpty()
    is JsonArray -> content.mapNotNull { it.at("text").str() }.joinToString("")
    else -> ""
}

/** POSTs [built] once; a transport failure maps to Timeout / Network. Non-2xx answers are returned as is. */
internal suspend fun postRaw(http: HttpTransport, built: BuiltRequest, key: String, timeoutMs: Long): HttpResponse =
    try {
        http.execute(
            HttpRequest(
                method = "POST",
                url = built.url,
                headers = built.headers,
                body = HttpBody.Bytes("application/json", built.body.toString().toByteArray(Charsets.UTF_8)),
                timeoutMs = timeoutMs,
            ),
        )
    } catch (e: HttpException) {
        throw LlmException(LlmErrors.transport(e, key))
    }

/**
 * POSTs [built] and returns the parsed JSON object of a 2xx answer. No retries. A transport failure maps to
 * Timeout / Network, a non-2xx status to Http, a 2xx body that is not a JSON object to InvalidOutput.
 */
internal suspend fun postJson(http: HttpTransport, built: BuiltRequest, key: String, timeoutMs: Long): JsonObject {
    val resp = postRaw(http, built, key, timeoutMs)
    if (resp.status !in 200..299) throw LlmException(LlmErrors.http(resp.status, resp.text, key))
    return LlmErrors.parseBody(resp.text)
}

internal fun invalid(message: String): LlmException = LlmException(LlmError.InvalidOutput(message))

internal fun JsonElement?.arrayOrEmpty(): JsonArray = this as? JsonArray ?: JsonArray(emptyList())
