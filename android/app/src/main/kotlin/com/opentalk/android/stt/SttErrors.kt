package com.opentalk.android.stt

import com.opentalk.android.api.HttpException
import com.opentalk.android.api.HttpResponse
import com.opentalk.android.model.SttErrorCode
import com.opentalk.android.model.SttException

/**
 * Port of `stt/errors.rs` (Package 2): HTTP status to [SttErrorCode], the English message table (with the Android
 * `STREAMING_ONLY` wording), and the secret redaction that keeps API keys out of every error text. Pure JVM, no regex.
 */
object SttErrors {
    /** Name used in place of the provider for user-run endpoints (Custom / Azure / self-hosted). */
    const val SELF_HOSTED_NAME = "Your server"

    /** `NOT_CONFIGURED` text of the on-device engine (used by Package 4). */
    const val ON_DEVICE_UNAVAILABLE = "Speech recognition isn't available on this device."

    private const val MAX_DETAIL_CHARS = 500
    private const val REDACTED = "[redacted]"

    /** Secrets shorter than this are not matched literally anywhere in a text (too likely to mangle ordinary words). */
    private const val MIN_SECRET_LEN = 8

    /** Shortest configured secret that is redacted in credential context (`key=`, `Bearer `, ...). */
    private const val MIN_CONTEXT_SECRET_LEN = 3

    /** Credential contexts for short secrets (lower case). The flag says whether whitespace must follow. */
    private val SHORT_CONTEXTS = listOf(
        "key=" to false, "token=" to false, "key:" to false, "token:" to false, "key\":" to false, "token\":" to false,
        "authorization:" to false, "bearer" to true, "token" to true,
    )

    // ---- constructors of the common errors -------------------------------------------------------------------

    fun notConfigured(provider: String): SttException =
        SttException(SttErrorCode.NOT_CONFIGURED, messageFor(SttErrorCode.NOT_CONFIGURED, provider, null, false))

    fun noSpeech(): SttException = SttException(SttErrorCode.NO_SPEECH, "No audio detected")

    fun streamingOnly(provider: String, model: String?): SttException =
        SttException(SttErrorCode.STREAMING_ONLY, messageFor(SttErrorCode.STREAMING_ONLY, provider, model, false))

    fun onDeviceUnavailable(): SttException = SttException(SttErrorCode.NOT_CONFIGURED, ON_DEVICE_UNAVAILABLE)

    /**
     * A 2xx response whose body cannot be used: "{P} returned an unexpected response." [what] says what was wrong and
     * [shape] is an optional structural hint (for example the top-level JSON keys). The body itself is never copied
     * into the detail: a successful reply carries dictated text.
     */
    fun badResponse(provider: String, selfHosted: Boolean, what: String, shape: String? = null): SttException {
        val name = if (selfHosted) SELF_HOSTED_NAME else provider
        return SttException(SttErrorCode.OTHER, "$name returned an unexpected response.", if (shape.isNullOrEmpty()) what else "$what ($shape)")
    }

    /** `PAYLOAD_TOO_LARGE` before the network: detail `"{n} bytes exceeds the {cap} byte limit"`. */
    fun payloadTooLarge(provider: String, selfHosted: Boolean, size: Int, cap: Int): SttException = SttException(
        SttErrorCode.PAYLOAD_TOO_LARGE,
        messageFor(SttErrorCode.PAYLOAD_TOO_LARGE, provider, null, selfHosted),
        "$size bytes exceeds the $cap byte limit",
    )

    // ---- classification --------------------------------------------------------------------------------------

    /** Status to code; [text] is the response body (matched lower-cased). */
    fun codeForStatus(status: Int, text: String, selfHosted: Boolean): SttErrorCode {
        val t = asciiLower(text)
        return when {
            status == 401 -> SttErrorCode.AUTH_FAILED
            (status == 400 || status == 403) && invalidKeySignal(t) -> SttErrorCode.AUTH_FAILED
            status == 402 -> SttErrorCode.QUOTA_EXHAUSTED
            (status == 400 || status == 403 || status == 429) && quotaSignal(t) -> SttErrorCode.QUOTA_EXHAUSTED
            status == 403 -> SttErrorCode.ACCESS_DENIED
            status == 429 -> SttErrorCode.RATE_LIMITED
            // A self-hosted 404 is far more often a wrong URL than a wrong model.
            status == 404 -> if (selfHosted && !modelSignal(t)) SttErrorCode.OTHER else SttErrorCode.MODEL_NOT_FOUND
            status == 400 && modelSignal(t) -> SttErrorCode.MODEL_NOT_FOUND
            status == 413 -> SttErrorCode.PAYLOAD_TOO_LARGE
            status == 400 || status == 415 || status == 422 -> SttErrorCode.BAD_REQUEST
            status == 408 || status == 504 -> SttErrorCode.TIMEOUT
            status in 500..599 -> SttErrorCode.UNAVAILABLE
            else -> SttErrorCode.OTHER
        }
    }

    /** English user-facing sentence for a code. */
    fun messageFor(code: SttErrorCode, provider: String, model: String?, selfHosted: Boolean): String {
        val m = model?.trim()?.takeIf { it.isNotEmpty() }
        if (selfHosted) {
            return when (code) {
                SttErrorCode.AUTH_FAILED -> "Your server rejected the API key."
                SttErrorCode.ACCESS_DENIED -> "Your server denied access. The key may not include this model."
                SttErrorCode.QUOTA_EXHAUSTED -> "Your server says the account is out of credit."
                SttErrorCode.RATE_LIMITED -> "Your server rate-limited the request. Wait a moment and try again."
                SttErrorCode.MODEL_NOT_FOUND -> if (m != null) "Your server doesn't recognize the model “$m”." else "Your server doesn't recognize the selected model."
                SttErrorCode.PAYLOAD_TOO_LARGE -> "This recording is too large for your server."
                SttErrorCode.BAD_REQUEST -> "Your server couldn't process this request."
                SttErrorCode.UNAVAILABLE -> "Your server is having problems right now. Try again shortly."
                SttErrorCode.TIMEOUT -> "Your server took too long to respond."
                SttErrorCode.UNREACHABLE -> "Couldn't reach your server. Check that it's running."
                SttErrorCode.NOT_CONFIGURED -> "No server URL is set for the custom endpoint."
                else -> genericMessage(code, SELF_HOSTED_NAME, m)
            }
        }
        return when (code) {
            SttErrorCode.AUTH_FAILED -> "$provider rejected your API key."
            SttErrorCode.ACCESS_DENIED -> "$provider denied access. Your key may not include this model."
            SttErrorCode.QUOTA_EXHAUSTED -> "Your $provider account is out of credit."
            SttErrorCode.RATE_LIMITED -> "$provider rate-limited the request. Wait a moment and try again."
            SttErrorCode.MODEL_NOT_FOUND -> if (m != null) "$provider doesn't recognize the model “$m”." else "$provider doesn't recognize the selected model."
            SttErrorCode.PAYLOAD_TOO_LARGE -> "This recording is too large for $provider."
            SttErrorCode.BAD_REQUEST -> "$provider couldn't process this request."
            SttErrorCode.UNAVAILABLE -> "$provider is having problems right now. Try again shortly."
            SttErrorCode.TIMEOUT -> "$provider took too long to respond."
            SttErrorCode.UNREACHABLE -> "Couldn't reach $provider. Check your connection."
            else -> genericMessage(code, provider, m)
        }
    }

    private fun genericMessage(code: SttErrorCode, provider: String, model: String?): String = when (code) {
        SttErrorCode.NO_SPEECH -> "No audio detected"
        // Android wording: the desktop text says "Turn on streaming", which does not exist in this app.
        SttErrorCode.STREAMING_ONLY ->
            if (model != null) "$provider $model only supports live transcription, which isn't available in this app. Choose another model."
            else "$provider only supports live transcription, which isn't available in this app. Choose another provider."
        SttErrorCode.NOT_CONFIGURED -> "No API key is set for $provider. Add it in Settings."
        SttErrorCode.CANCELLED -> "Transcription cancelled."
        else -> "$provider returned an unexpected error."
    }

    /** Classifies a non-2xx answer. The body is redacted (and the configured [secrets] removed) before it enters the detail. */
    fun classify(
        provider: String,
        model: String?,
        selfHosted: Boolean,
        status: Int,
        body: String,
        secrets: List<String> = emptyList(),
    ): SttException {
        val code = codeForStatus(status, body, selfHosted)
        return SttException(code, messageFor(code, provider, model, selfHosted), "HTTP $status: ${sanitizeDetail(body, secrets)}", status)
    }

    /** Returns [resp] when it is 2xx, else throws the classified error (with ` (request id X)` from `x-request-id` / `request-id` / `cf-ray`). */
    fun check(
        resp: HttpResponse,
        provider: String,
        model: String?,
        selfHosted: Boolean,
        secrets: List<String> = emptyList(),
    ): HttpResponse {
        if (resp.status in 200..299) return resp
        val err = classify(provider, model, selfHosted, resp.status, resp.text, secrets)
        val id = listOf("x-request-id", "request-id", "cf-ray").firstNotNullOfOrNull { resp.headers[it] }
        val detail = if (id != null) "${err.detail} (request id ${redact(id, secrets)})" else err.detail
        throw SttException(err.code, err.userMessage, detail, err.status)
    }

    /** Transport-level failure (DNS / connect / TLS / timeout): timeout gives TIMEOUT, anything else UNREACHABLE. */
    fun fromTransport(provider: String, selfHosted: Boolean, e: HttpException, secrets: List<String> = emptyList()): SttException {
        val code = if (e.timeout) SttErrorCode.TIMEOUT else SttErrorCode.UNREACHABLE
        return SttException(code, messageFor(code, provider, null, selfHosted), redact(e.message.orEmpty(), secrets))
    }

    /** Re-redacts every text of [e] with the configured [secrets]; used by the dispatcher as a last line of defence. */
    fun scrub(e: SttException, secrets: List<String>): SttException {
        if (secrets.isEmpty()) return e
        val message = redact(e.userMessage, secrets)
        val detail = redact(e.detail, secrets)
        if (message == e.userMessage && detail == e.detail) return e
        return SttException(e.code, message, detail, e.status)
    }

    // ---- signals (hand-rolled equivalents of the OpenWhispr regexes; input is ASCII-lowercased) --------------

    private fun isSep(c: Char) = c == ' ' || c == '_' || c == '-'

    /** `invalid[ _-]?(x-)?api[ _-]?key` */
    private fun invalidApiKey(t: String): Boolean {
        var from = 0
        while (true) {
            val p = t.indexOf("invalid", from)
            if (p < 0) return false
            var i = p + "invalid".length
            if (i < t.length && isSep(t[i])) i++
            if (t.startsWith("x-", i)) i += 2
            if (t.startsWith("api", i)) {
                i += 3
                if (i < t.length && isSep(t[i])) i++
                if (t.startsWith("key", i)) return true
            }
            from = p + "invalid".length
        }
    }

    private fun invalidKeySignal(t: String): Boolean =
        listOf("incorrect api key", "api_key_invalid", "authentication_error", "unauthorized").any { it in t } || invalidApiKey(t)

    private fun quotaSignal(t: String): Boolean = listOf(
        "insufficient_quota", "credit balance", "insufficient credits", "insufficient balance", "insufficient funds",
        "out of credits", "payment required",
    ).any { it in t }

    /**
     * `model_not_found | model[^.\n]{0,80}(not found|does not exist|not available|is not supported)
     *  | (unknown|invalid|unsupported) model`
     */
    private fun modelSignal(t: String): Boolean {
        if ("model_not_found" in t || listOf("unknown model", "invalid model", "unsupported model").any { it in t }) return true
        var from = 0
        while (true) {
            val p = t.indexOf("model", from)
            if (p < 0) return false
            val start = p + "model".length
            val segEnd = (start until t.length).firstOrNull { t[it] == '.' || t[it] == '\n' } ?: t.length
            val seg = t.substring(start, segEnd)
            if (listOf("not found", "does not exist", "not available", "is not supported").any { ph ->
                    val at = seg.indexOf(ph)
                    at in 0..80
                }
            ) {
                return true
            }
            from = start
        }
    }

    // ---- redaction -------------------------------------------------------------------------------------------

    private fun isWord(c: Char) = isAsciiAlnum(c) || c == '_'

    private fun isAsciiAlnum(c: Char) = (c in 'a'..'z') || (c in 'A'..'Z') || (c in '0'..'9')

    /** ASCII-only lower casing: keeps every index of the original string valid. */
    private fun asciiLower(s: String): String {
        var out: CharArray? = null
        for (i in s.indices) {
            val c = s[i]
            if (c in 'A'..'Z') {
                if (out == null) out = s.toCharArray()
                out[i] = c + 32
            }
        }
        return if (out == null) s else String(out)
    }

    private fun runLen(s: String, from: Int, ok: (Char) -> Boolean): Int {
        var n = 0
        while (from + n < s.length && ok(s[from + n])) n++
        return n
    }

    private fun utf8Len(s: String) = s.toByteArray(Charsets.UTF_8).size

    /** Redacts patterns shaped like keys and the literal configured [secrets] (and their percent-encoded forms). */
    fun redact(text: String, secrets: List<String> = emptyList()): String = redactPatterns(stripSecrets(text, secrets))

    private fun stripSecrets(text: String, secrets: List<String>): String {
        val long = mutableListOf<String>()
        val short = mutableListOf<String>()
        for (raw in secrets) {
            val s = raw.trim()
            val bytes = utf8Len(s)
            if (bytes < MIN_CONTEXT_SECRET_LEN) continue
            val enc = SttPrompt.percentEncode(s)
            if (bytes < MIN_SECRET_LEN) {
                for (v in listOf(s, enc)) if (v !in short) short += v
                continue
            }
            // both encoder flavours: the batch one keeps `!*'()`, the streaming one escapes them
            val strict = buildString { for (c in enc) if (c in "!*'()") append('%').append(HEX[c.code shr 4]).append(HEX[c.code and 0xF]) else append(c) }
            for (v in listOf(s, enc, strict)) if (v !in long) long += v
        }
        long.sortByDescending { it.length }
        var out = text
        for (s in long) out = replaceAll(out, s)
        if (short.isNotEmpty()) out = redactShort(out, short)
        return out
    }

    private fun replaceAll(text: String, needle: String): String {
        if ('%' !in needle) return if (needle in text) text.replace(needle, REDACTED) else text
        val out = StringBuilder(text.length)
        var i = 0
        var copied = 0
        while (i + needle.length <= text.length) {
            if (eqPctInsensitive(text, i, needle)) {
                out.append(text, copied, i).append(REDACTED)
                i += needle.length
                copied = i
            } else {
                i++
            }
        }
        out.append(text, copied, text.length)
        return out.toString()
    }

    /** Compares [needle] with [hay] at [at], letting the two hex digits after each `%` differ in case. */
    private fun eqPctInsensitive(hay: String, at: Int, needle: String): Boolean {
        var hexLeft = 0
        for (k in needle.indices) {
            val a = hay[at + k]
            val b = needle[k]
            val same = if (hexLeft > 0) a.equals(b, ignoreCase = true) else a == b
            if (!same) return false
            hexLeft = if (hexLeft > 0) hexLeft - 1 else if (b == '%') 2 else 0
        }
        return true
    }

    private fun isTokenChar(c: Char) = isAsciiAlnum(c) || c in "_-~%+/="

    private fun redactShort(text: String, secrets: List<String>): String {
        val lower = asciiLower(text)
        val hits = mutableListOf<Pair<Int, Int>>()
        for ((ctx, needsWs) in SHORT_CONTEXTS) {
            var from = 0
            while (true) {
                val at = lower.indexOf(ctx, from)
                if (at < 0) break
                from = at + 1
                var p = at + ctx.length
                val ws = runLen(text, p) { it == ' ' || it == '\t' }
                if (needsWs && ws == 0) continue
                p += ws
                if (p < text.length && (text[p] == '"' || text[p] == '\'')) p++
                val end = secrets.filter { text.startsWith(it, p) }.maxOfOrNull { p + it.length } ?: continue
                val glued = when {
                    end >= text.length -> false
                    text[end] == '.' -> end + 1 < text.length && isAsciiAlnum(text[end + 1])
                    else -> isTokenChar(text[end])
                }
                if (!glued) hits += p to end
            }
        }
        if (hits.isEmpty()) return text
        hits.sortWith(compareBy({ it.first }, { it.second }))
        val out = StringBuilder(text.length)
        var copied = 0
        for ((start, end) in hits) {
            if (start < copied) continue // overlaps a span already redacted
            out.append(text, copied, start).append(REDACTED)
            copied = end
        }
        out.append(text, copied, text.length)
        return out.toString()
    }

    private fun startsCi(text: String, at: Int, prefix: String) = text.regionMatches(at, prefix, 0, prefix.length, ignoreCase = true)

    private fun redactPatterns(text: String): String {
        val out = StringBuilder(text.length)
        var i = 0
        var copied = 0
        while (i < text.length) {
            if (i > 0 && isWord(text[i - 1])) {
                i++
                continue
            }
            var hitEnd = -1
            var rep = ""
            val bearer = startsCi(text, i, "bearer")
            if (bearer || startsCi(text, i, "token")) {
                val word = if (bearer) 6 else 5
                val ws = runLen(text, i + word) { it.isWhitespace() && it.code < 128 }
                if (ws > 0) {
                    val n = runLen(text, i + word + ws) { isAsciiAlnum(it) || it in "._~+/=-" }
                    if (n >= (if (bearer) 4 else 16)) {
                        hitEnd = i + word + ws + n
                        rep = if (bearer) "Bearer $REDACTED" else "Token $REDACTED"
                    }
                }
            } else if (text.startsWith("sk-", i)) {
                val n = runLen(text, i + 3) { isAsciiAlnum(it) || it in "_*.-" }
                if (n >= 4) {
                    hitEnd = i + 3 + n
                    rep = REDACTED
                }
            } else if (text.startsWith("gsk_", i) || text.startsWith("xai-", i)) {
                val n = runLen(text, i + 4) { isAsciiAlnum(it) || it == '*' }
                if (n >= 4) {
                    hitEnd = i + 4 + n
                    rep = REDACTED
                }
            } else if (text.startsWith("AIza", i)) {
                val n = runLen(text, i + 4) { isAsciiAlnum(it) || it == '_' || it == '-' }
                if (n >= 4) {
                    hitEnd = i + 4 + n
                    rep = REDACTED
                }
            }
            if (hitEnd >= 0) {
                out.append(text, copied, i).append(rep)
                i = hitEnd
                copied = hitEnd
            } else {
                i++
            }
        }
        out.append(text, copied, text.length)
        return out.toString()
    }

    /** Redacted, single-line, length-bounded body for [SttException.detail]; HTML pages collapse to a marker. */
    fun sanitizeDetail(body: String, secrets: List<String> = emptyList()): String {
        val lower = asciiLower(body)
        if (listOf("<!doctype", "<html", "<body", "<head").any { it in lower }) return "<HTML response>"
        val flat = redact(body, secrets).trim().split(WHITESPACE).filter { it.isNotEmpty() }.joinToString(" ")
        val count = flat.codePointCount(0, flat.length)
        return if (count > MAX_DETAIL_CHARS) flat.substring(0, flat.offsetByCodePoints(0, MAX_DETAIL_CHARS)) + "…" else flat
    }

    private val WHITESPACE = Regex("\\s+")
    private const val HEX = "0123456789ABCDEF"
}
