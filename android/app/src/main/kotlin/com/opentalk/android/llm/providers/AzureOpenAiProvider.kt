package com.opentalk.android.llm.providers

import com.opentalk.android.api.HttpTransport
import com.opentalk.android.llm.LlmDeadline
import com.opentalk.android.llm.LlmErrors
import com.opentalk.android.llm.LlmModelRules
import com.opentalk.android.model.LlmException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Locale

/** One Azure completion: the resource, the deployment (URL) and the underlying model (decides the request shape). */
data class AzureCall(
    /** `https://<resource>.openai.azure.com`, see [AzureOpenAiProvider.normalizeEndpoint]. */
    val endpoint: String,
    val deployment: String,
    /** `azure_model` when set, else the deployment name. */
    val model: String,
    val apiVersion: String,
    val key: String,
    val system: String,
    val user: String,
    val maxTokens: Int,
)

/**
 * Azure OpenAI chat completions: `POST {endpoint}/openai/deployments/{deployment}/chat/completions?api-version={ver}` with
 * the resource key in `api-key` (port of desktop `llm/enterprise/azure.rs`). Reasoning deployments get the
 * `max_completion_tokens` shape; ONE adaptive retry inside the same deadline switches the shape when a 400 blames a parameter.
 */
object AzureOpenAiProvider {
    const val DEFAULT_API_VERSION = "2024-10-21"
    private const val REASONING_BUDGET_FLOOR = 4096

    /** A bare host gets `https://`; plain `http://` is refused because the `api-key` header would cross the network in clear text. */
    fun normalizeEndpoint(raw: String): String? {
        val trimmed = raw.trim()
        val scheme = if ("://" in trimmed) trimmed.substringBefore("://") else "https"
        val rest = (if ("://" in trimmed) trimmed.substringAfter("://") else trimmed).trimEnd('/')
        return if (scheme.equals("https", ignoreCase = true) && rest.isNotEmpty()) "https://$rest" else null
    }

    /** RFC 3986 percent-encoding of everything except unreserved characters (UTF-8 bytes). */
    fun uriEncode(s: String): String {
        val sb = StringBuilder(s.length)
        for (b in s.toByteArray(Charsets.UTF_8)) {
            val c = b.toInt() and 0xFF
            val ch = c.toChar()
            if (ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '-' || ch == '_' || ch == '.' || ch == '~') {
                sb.append(ch)
            } else {
                sb.append('%').append("%02X".format(Locale.ROOT, c))
            }
        }
        return sb.toString()
    }

    fun url(call: AzureCall): String =
        "${call.endpoint}/openai/deployments/${uriEncode(call.deployment)}/chat/completions?api-version=${uriEncode(call.apiVersion)}"

    /**
     * Classic shape `{"messages","temperature":0,"max_tokens":N}`; reasoning shape `{"messages","max_completion_tokens":
     * max(N,4096)}` plus `reasoning_effort` when the api-version knows it ([dropEffort] omits it).
     */
    fun body(call: AzureCall, reasoning: Boolean, dropEffort: Boolean = false): JsonObject = buildJsonObject {
        put("messages", chatMessages(call.system, call.user))
        if (reasoning) {
            put("max_completion_tokens", maxOf(call.maxTokens, REASONING_BUDGET_FLOOR))
            if (!dropEffort && LlmModelRules.azureSupportsReasoningEffort(call.apiVersion)) {
                LlmModelRules.openaiReasoningEffort(call.model)?.let { put("reasoning_effort", it) }
            }
        } else {
            put("temperature", 0)
            put("max_tokens", call.maxTokens)
        }
    }

    fun build(call: AzureCall, reasoning: Boolean = LlmModelRules.azureIsReasoning(call.model), dropEffort: Boolean = false) =
        BuiltRequest(url(call), mapOf("api-key" to call.key), body(call, reasoning, dropEffort))

    /** `choices[0].message.content` (string or text parts); an embedded `error` counts only when there is no `choices`. */
    fun parse(v: JsonObject, key: String): String {
        if (v["choices"] == null) LlmErrors.embedded(v, key)?.let { throw LlmException(it) }
        val text = chatChoiceText(v)
        if (text.isBlank()) throw invalid("empty completion")
        return text
    }

    /** What a 400 body says about the offending parameter: `error.code`, `error.param`, and the lower-cased message. */
    internal class ParamError(body: String) {
        private val json: JsonObject? = try {
            Json.parseToJsonElement(body) as? JsonObject
        } catch (_: Exception) {
            null
        }

        private fun field(vararg path: String): String? =
            json.at(*path).str()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }

        val code = field("error", "code")
        val param = field("error", "param")
        val text = field("error", "message") ?: body.lowercase(Locale.ROOT)

        /**
         * Does this error blame one of [names]? With a JSON `code`, only `unsupported_parameter` / `unsupported_value` /
         * `unknown_parameter` count, and `param` (when present) must name the field; a generic code counts only when the
         * message says the argument is unrecognized. Without a code a substring check decides.
         */
        fun blames(vararg names: String): Boolean {
            val named = names.any { it in text }
            return when (code) {
                "unsupported_parameter", "unsupported_value", "unknown_parameter" ->
                    if (param != null) names.any { it == param } else named
                null -> named
                else -> "unrecognized request argument" in text && named
            }
        }
    }

    /**
     * A 400 that says the other body shape is needed: true = switch to the reasoning shape (the deployment rejected
     * `temperature` / `max_tokens`), false = back to classic (it rejected `max_completion_tokens`), null for anything else.
     */
    fun shapeSwitch(status: Int, body: String, triedReasoning: Boolean): Boolean? {
        if (status != 400) return null
        val e = ParamError(body)
        return if (triedReasoning) {
            if (e.blames("max_completion_tokens")) false else null
        } else {
            if (e.blames("temperature", "max_tokens")) true else null
        }
    }

    /** A 400 on a reasoning-shaped request that rejects `reasoning_effort`. */
    fun rejectsReasoningEffort(status: Int, body: String): Boolean = status == 400 && ParamError(body).blames("reasoning_effort")

    /** At most one retry (two requests in all), each bounded by the remaining [deadline]. */
    suspend fun complete(http: HttpTransport, call: AzureCall, deadline: LlmDeadline): String {
        var reasoning = LlmModelRules.azureIsReasoning(call.model)
        var dropEffort = false
        var retried = false
        while (true) {
            val built = build(call, reasoning, dropEffort)
            val resp = postRaw(http, built, call.key, deadline.remainingMs())
            if (resp.status in 200..299) return parse(LlmErrors.parseBody(resp.text), call.key)
            val body = resp.text
            if (!retried) {
                val next = shapeSwitch(resp.status, body, reasoning)
                if (next != null) {
                    retried = true
                    reasoning = next
                    continue
                }
                if (reasoning && "reasoning_effort" in built.body && rejectsReasoningEffort(resp.status, body)) {
                    retried = true
                    dropEffort = true
                    continue
                }
            }
            throw LlmException(LlmErrors.http(resp.status, body, call.key))
        }
    }
}
