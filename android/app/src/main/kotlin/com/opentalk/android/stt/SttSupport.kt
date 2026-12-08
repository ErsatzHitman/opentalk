package com.opentalk.android.stt

import com.opentalk.android.api.HttpBody
import com.opentalk.android.api.HttpException
import com.opentalk.android.api.HttpRequest
import com.opentalk.android.api.HttpResponse
import com.opentalk.android.api.HttpTransport
import com.opentalk.android.model.SttCredentials
import com.opentalk.android.model.SttException
import com.opentalk.android.model.SttOptions
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Size caps (section 10.1). */
object SttLimits {
    /** 25 MiB: OpenAI, Groq, xAI, Mistral, Deepgram, Tinfoil, Custom, Corti. */
    const val BYOK_FILE_LIMIT = 25 * 1024 * 1024

    /** 14 MiB: Gemini and OpenRouter inline the audio as base64. */
    const val INLINE_AUDIO_LIMIT = 14 * 1024 * 1024

    const val DEFAULT_TIMEOUT_MS = 30_000L
}

/** Shared helpers of the providers (port of the `pub(crate)` helpers in `stt/providers/mod.rs`). */
internal object SttSupport {
    fun timeoutMs(opts: SttOptions): Long = if (opts.timeoutMs <= 0) SttLimits.DEFAULT_TIMEOUT_MS else opts.timeoutMs

    fun modelOr(opts: SttOptions, default: String): String = opts.model.trim().ifEmpty { default }

    /** The trimmed API key, or the `NOT_CONFIGURED` error ("No API key is set for {P}. Add it in Settings."). */
    fun apiKey(creds: SttCredentials, provider: String): String =
        creds.apiKey?.trim()?.takeIf { it.isNotEmpty() } ?: throw SttErrors.notConfigured(provider)

    fun extra(creds: SttCredentials, name: String): String? = creds.extra[name]?.trim()?.takeIf { it.isNotEmpty() }

    fun checkSize(provider: String, selfHosted: Boolean, wavSize: Int, cap: Int) {
        if (wavSize > cap) throw SttErrors.payloadTooLarge(provider, selfHosted, wavSize, cap)
    }

    /** POST of [body]; transport failures and non-2xx answers are mapped to [SttException]. */
    suspend fun send(
        http: HttpTransport,
        req: HttpRequest,
        provider: String,
        model: String?,
        selfHosted: Boolean,
        secrets: List<String>,
    ): HttpResponse {
        val resp = try {
            http.execute(req)
        } catch (e: HttpException) {
            throw SttErrors.fromTransport(provider, selfHosted, e, secrets)
        }
        return SttErrors.check(resp, provider, model, selfHosted, secrets)
    }

    fun post(url: String, headers: Map<String, String>, body: HttpBody, timeoutMs: Long) =
        HttpRequest("POST", url, headers, body, timeoutMs)

    fun jsonBody(json: JsonElement): HttpBody = HttpBody.Bytes("application/json", json.toString().toByteArray(Charsets.UTF_8))

    /** Parses [text] as JSON, or throws the "unexpected response" error. */
    fun parseJson(text: String, provider: String, selfHosted: Boolean): JsonElement = try {
        Json.parseToJsonElement(text)
    } catch (e: SerializationException) {
        throw SttErrors.badResponse(provider, selfHosted, "invalid JSON", "${text.length} chars")
    } catch (e: IllegalArgumentException) {
        throw SttErrors.badResponse(provider, selfHosted, "invalid JSON", "${text.length} chars")
    }

    /** Top-level key names of a JSON object, for error details (never values). */
    fun shape(element: JsonElement): String =
        (element as? JsonObject)?.keys?.take(20)?.joinToString(",", prefix = "keys: ") ?: element::class.simpleName.orEmpty()
}

internal fun JsonElement?.asObject(): JsonObject? = this as? JsonObject

internal fun JsonElement?.asArray(): JsonArray? = this as? JsonArray

/** The string value of a JSON string primitive, else null (numbers, booleans and null are not strings). */
internal fun JsonElement?.asString(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

internal operator fun JsonElement?.get(key: String): JsonElement? = (this as? JsonObject)?.get(key)

internal operator fun JsonElement?.get(index: Int): JsonElement? = (this as? JsonArray)?.getOrNull(index)
