package com.opentalk.android.llm

import com.opentalk.android.api.HttpException
import com.opentalk.android.model.LlmError
import com.opentalk.android.model.LlmException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/** LLM error detail / redaction, port of `llm/providers/mod.rs` (`error_detail`, `redact`, `embedded_error`). */
object LlmErrors {
    const val REDACTED = "[redacted]"
    const val MAX_DETAIL_CHARS = 300

    private val parser = Json { isLenient = false }
    private val whitespace = Regex("[\\p{javaWhitespace}\\p{Zs}]+")

    /** Replaces every occurrence of [key] in [text] when the key is 8 characters or longer (shorter keys are not redacted). */
    fun redact(text: String, key: String): String = if (key.length >= 8) text.replace(key, REDACTED) else text

    /**
     * Short, single-line, secret-free description of an error body: `error.message`, or `error` as a string, or the raw
     * body; whitespace collapsed, key redacted, cut to 300 characters plus an ellipsis.
     */
    fun errorDetail(body: String, key: String): String {
        val parsed = try {
            parser.parseToJsonElement(body)
        } catch (_: Exception) {
            null
        }
        val error = (parsed as? JsonObject)?.get("error")
        val message = when (error) {
            is JsonObject -> stringOf(error["message"])
            is JsonPrimitive -> stringOf(error)
            else -> null
        } ?: body
        val oneLine = redact(message.split(whitespace).filter(String::isNotEmpty).joinToString(" "), key)
        val count = oneLine.codePointCount(0, oneLine.length)
        if (count <= MAX_DETAIL_CHARS) return oneLine
        return oneLine.substring(0, oneLine.offsetByCodePoints(0, MAX_DETAIL_CHARS)) + "\u2026"
    }

    /**
     * A non-null `error` object inside a 2xx answer (OpenRouter and some gateways do this): Http with `error.code` when it
     * is in 100..599, else 502.
     */
    fun embedded(v: JsonObject, key: String): LlmError.Http? {
        val error = v["error"]?.takeIf { it !is JsonNull } ?: return null
        val code = ((error as? JsonObject)?.get("code") as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
        val status = code?.takeIf { it in 100..599 } ?: 502
        return LlmError.Http(status, errorDetail(v.toString(), key))
    }

    /** Non-2xx answer. */
    fun http(status: Int, body: String, key: String): LlmError.Http = LlmError.Http(status, errorDetail(body, key))

    /** Transport failure: the transport's timeout flag decides, anything else is a (redacted) network error. */
    fun transport(e: HttpException, key: String): LlmError =
        if (e.timeout) LlmError.Timeout else LlmError.Network(redact(e.message.orEmpty(), key))

    /** Parses a 2xx body; anything but a JSON object is InvalidOutput. */
    fun parseBody(body: String): JsonObject {
        val parsed: JsonElement? = if (body.trimStart().startsWith("{")) {
            try {
                parser.parseToJsonElement(body)
            } catch (_: Exception) {
                null
            }
        } else {
            null
        }
        return parsed as? JsonObject ?: throw LlmException(LlmError.InvalidOutput("response was not JSON"))
    }

    /** `empty completion (reason)`, the message every provider uses when the model produced no text. */
    fun emptyCompletion(reason: String?): LlmError.InvalidOutput =
        LlmError.InvalidOutput("empty completion (${reason ?: "no text in response"})")

    private fun stringOf(e: JsonElement?): String? = (e as? JsonPrimitive)?.takeIf { it.isString }?.content
}
