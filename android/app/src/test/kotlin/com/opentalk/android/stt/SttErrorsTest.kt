package com.opentalk.android.stt

import com.opentalk.android.api.HttpException
import com.opentalk.android.api.HttpResponse
import com.opentalk.android.model.SttErrorCode
import com.opentalk.android.model.SttErrorCode as C
import com.opentalk.android.model.SttException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SttErrorsTest {
    private fun code(status: Int, body: String, selfHosted: Boolean = false) = SttErrors.codeForStatus(status, body, selfHosted)
    private fun classify(p: String, status: Int, body: String) = SttErrors.classify(p, null, false, status, body)

    @Test
    fun statusMapping() {
        assertEquals(C.AUTH_FAILED, code(401, ""))
        assertEquals(C.AUTH_FAILED, code(403, "{\"error\":\"Invalid API key provided\"}"))
        assertEquals(C.AUTH_FAILED, code(400, "API_KEY_INVALID: API key not valid"))
        assertEquals(C.AUTH_FAILED, code(400, "invalid x-api-key"))
        assertEquals(C.AUTH_FAILED, code(400, "Incorrect API key provided"))
        assertEquals(C.AUTH_FAILED, code(403, "authentication_error"))
        assertEquals(C.AUTH_FAILED, code(400, "Unauthorized"))
        assertEquals(C.QUOTA_EXHAUSTED, code(402, ""))
        assertEquals(C.QUOTA_EXHAUSTED, code(429, "insufficient_quota: You exceeded your current quota"))
        assertEquals(C.QUOTA_EXHAUSTED, code(400, "Your credit balance is too low"))
        assertEquals(C.QUOTA_EXHAUSTED, code(403, "insufficient funds"))
        assertEquals(C.ACCESS_DENIED, code(403, "nope"))
        assertEquals(C.RATE_LIMITED, code(429, "Rate limit reached for requests"))
        // Gemini / Groq 429s mention quota and billing but are plain rate limits.
        assertEquals(C.RATE_LIMITED, code(429, "You exceeded your current quota, please check your plan and billing details"))
        assertEquals(C.MODEL_NOT_FOUND, code(404, ""))
        assertEquals(C.MODEL_NOT_FOUND, code(400, "The model `foo` does not exist"))
        assertEquals(C.MODEL_NOT_FOUND, code(400, "model_not_found"))
        assertEquals(C.MODEL_NOT_FOUND, code(400, "Unsupported model: x"))
        assertEquals(C.PAYLOAD_TOO_LARGE, code(413, ""))
        assertEquals(C.BAD_REQUEST, code(400, "bad"))
        assertEquals(C.BAD_REQUEST, code(415, ""))
        assertEquals(C.BAD_REQUEST, code(422, ""))
        assertEquals(C.TIMEOUT, code(408, ""))
        assertEquals(C.TIMEOUT, code(504, ""))
        assertEquals(C.UNAVAILABLE, code(500, ""))
        assertEquals(C.UNAVAILABLE, code(503, ""))
        assertEquals(C.OTHER, code(302, ""))
        assertEquals(C.OTHER, code(418, ""))
    }

    @Test
    fun modelSignalWindowAndSentenceBoundary() {
        assertEquals(C.MODEL_NOT_FOUND, code(400, "the model `x` is not supported"))
        assertEquals(C.BAD_REQUEST, code(400, "model. not found"))
        assertEquals(C.BAD_REQUEST, code(400, "model" + " ".repeat(90) + " not found"))
        assertEquals(C.MODEL_NOT_FOUND, code(400, "model" + " ".repeat(70) + "not found"))
    }

    @Test
    fun selfHosted404IsAWrongUrlUnlessTheBodyNamesTheModel() {
        val e = SttErrors.classify("Custom", "whisper-1", true, 404, "page not found")
        assertEquals(C.OTHER, e.code)
        assertEquals("Your server returned an unexpected error.", e.userMessage)
        val m = SttErrors.classify("Custom", "whisper-9", true, 404, "model whisper-9 does not exist")
        assertEquals(C.MODEL_NOT_FOUND, m.code)
        assertEquals("Your server doesn't recognize the model “whisper-9”.", m.userMessage)
    }

    @Test
    fun friendlyMessages() {
        assertEquals("OpenAI rejected your API key.", classify("OpenAI", 401, "").userMessage)
        assertEquals("Groq rate-limited the request. Wait a moment and try again.", classify("Groq", 429, "").userMessage)
        assertEquals("Your xAI account is out of credit.", classify("xAI", 402, "").userMessage)
        assertEquals("Mistral is having problems right now. Try again shortly.", classify("Mistral", 503, "").userMessage)
        assertEquals("Gemini doesn't recognize the model “g-1”.", SttErrors.classify("Gemini", "g-1", false, 404, "").userMessage)
        assertEquals("Gemini doesn't recognize the selected model.", classify("Gemini", 404, "").userMessage)
        assertEquals("This recording is too large for Gemini.", classify("Gemini", 413, "").userMessage)
        assertEquals("OpenAI denied access. Your key may not include this model.", classify("OpenAI", 403, "").userMessage)
        assertEquals("OpenAI couldn't process this request.", classify("OpenAI", 422, "").userMessage)
        assertEquals("OpenAI took too long to respond.", classify("OpenAI", 504, "").userMessage)
        assertEquals("OpenAI returned an unexpected error.", classify("OpenAI", 302, "").userMessage)
    }

    @Test
    fun selfHostedMessages() {
        val h = { c: SttErrorCode -> SttErrors.messageFor(c, "Custom", null, true) }
        assertEquals("Your server rejected the API key.", h(C.AUTH_FAILED))
        assertEquals("Your server denied access. The key may not include this model.", h(C.ACCESS_DENIED))
        assertEquals("Your server says the account is out of credit.", h(C.QUOTA_EXHAUSTED))
        assertEquals("Your server rate-limited the request. Wait a moment and try again.", h(C.RATE_LIMITED))
        assertEquals("Your server doesn't recognize the selected model.", h(C.MODEL_NOT_FOUND))
        assertEquals("This recording is too large for your server.", h(C.PAYLOAD_TOO_LARGE))
        assertEquals("Your server couldn't process this request.", h(C.BAD_REQUEST))
        assertEquals("Your server is having problems right now. Try again shortly.", h(C.UNAVAILABLE))
        assertEquals("Your server took too long to respond.", h(C.TIMEOUT))
        assertEquals("Couldn't reach your server. Check that it's running.", h(C.UNREACHABLE))
        assertEquals("No server URL is set for the custom endpoint.", h(C.NOT_CONFIGURED))
        assertEquals("Your server returned an unexpected error.", h(C.OTHER))
    }

    @Test
    fun genericAndAndroidSpecificMessages() {
        assertEquals("No API key is set for OpenAI. Add it in Settings.", SttErrors.notConfigured("OpenAI").userMessage)
        assertEquals(C.NOT_CONFIGURED, SttErrors.notConfigured("OpenAI").code)
        assertEquals("No audio detected", SttErrors.noSpeech().userMessage)
        assertEquals(C.NO_SPEECH, SttErrors.noSpeech().code)
        assertEquals("Transcription cancelled.", SttErrors.messageFor(C.CANCELLED, "OpenAI", null, false))
        // Android wording: no "turn on streaming"
        val s = SttErrors.streamingOnly("Gemini", "gemini-3.5-transcribe-live")
        assertEquals(C.STREAMING_ONLY, s.code)
        assertEquals("Gemini gemini-3.5-transcribe-live only supports live transcription, which isn't available in this app. Choose another model.", s.userMessage)
        assertFalse(s.userMessage.contains("streaming", ignoreCase = true))
        assertEquals(
            "AssemblyAI only supports live transcription, which isn't available in this app. Choose another provider.",
            SttErrors.streamingOnly("AssemblyAI", null).userMessage,
        )
        assertEquals("Speech recognition isn't available on this device.", SttErrors.onDeviceUnavailable().userMessage)
        assertEquals(C.NOT_CONFIGURED, SttErrors.onDeviceUnavailable().code)
    }

    @Test
    fun badResponseNeverCarriesTheBody() {
        val e = SttErrors.badResponse("OpenAI", false, "no `text` field", "keys: id")
        assertEquals(C.OTHER, e.code)
        assertEquals("OpenAI returned an unexpected response.", e.userMessage)
        assertEquals("no `text` field (keys: id)", e.detail)
        assertEquals("Your server returned an unexpected response.", SttErrors.badResponse("Custom", true, "x").userMessage)
    }

    @Test
    fun payloadTooLargeDetail() {
        val e = SttErrors.payloadTooLarge("Groq", false, 26_214_444, 26_214_400)
        assertEquals(C.PAYLOAD_TOO_LARGE, e.code)
        assertEquals("This recording is too large for Groq.", e.userMessage)
        assertEquals("26214444 bytes exceeds the 26214400 byte limit", e.detail)
    }

    @Test
    fun detailIsRedactedFlatAndBounded() {
        val e = classify("OpenAI", 401, "{\n \"error\": \"bad key sk-abcdefghijkl\"\n}")
        assertFalse(e.detail.contains("abcdefghijkl"))
        assertFalse(e.detail.contains('\n'))
        assertTrue(e.detail, e.detail.startsWith("HTTP 401: "))
        assertEquals(401, e.status)
        val long = classify("OpenAI", 500, "x ".repeat(1000))
        assertTrue(long.detail.codePointCount(0, long.detail.length) < 520)
        assertEquals("HTTP 502: <HTML response>", classify("OpenAI", 502, "<!DOCTYPE html><html>").detail)
    }

    @Test
    fun requestIdIsAppendedFromTheKnownHeaders() {
        fun resp(h: Map<String, String>) = HttpResponse(500, h, "oops".toByteArray())
        fun detail(h: Map<String, String>) = try {
            SttErrors.check(resp(h), "OpenAI", null, false); ""
        } catch (e: SttException) {
            e.detail
        }
        assertEquals("HTTP 500: oops (request id req_1)", detail(mapOf("x-request-id" to "req_1")))
        assertEquals("HTTP 500: oops (request id r2)", detail(mapOf("request-id" to "r2")))
        assertEquals("HTTP 500: oops (request id ray3)", detail(mapOf("cf-ray" to "ray3")))
        assertEquals("HTTP 500: oops (request id first)", detail(mapOf("x-request-id" to "first", "cf-ray" to "second")))
        assertEquals("HTTP 500: oops", detail(emptyMap()))
        val ok = HttpResponse(204, emptyMap(), ByteArray(0))
        assertSame(ok, SttErrors.check(ok, "OpenAI", null, false))
    }

    @Test
    fun requestIdIsRedactedToo() {
        val r = HttpResponse(500, mapOf("x-request-id" to "id-SECRETKEY99"), "x".toByteArray())
        try {
            SttErrors.check(r, "P", null, false, listOf("SECRETKEY99"))
            fail()
        } catch (e: SttException) {
            assertFalse(e.detail, e.detail.contains("SECRETKEY99"))
        }
    }

    @Test
    fun transportErrors() {
        val t = SttErrors.fromTransport("Groq", false, HttpException(true, "timeout"))
        assertEquals(C.TIMEOUT, t.code)
        assertEquals("Groq took too long to respond.", t.userMessage)
        val n = SttErrors.fromTransport("Groq", false, HttpException(false, "dns"))
        assertEquals(C.UNREACHABLE, n.code)
        assertEquals("Couldn't reach Groq. Check your connection.", n.userMessage)
        assertNull(n.status)
        assertEquals("Couldn't reach your server. Check that it's running.", SttErrors.fromTransport("Custom", true, HttpException(false, "x")).userMessage)
        // a URL-borne key in the transport error text is removed
        val key = "dg3f9a1c77b25e0d84aa6c1e"
        assertFalse(SttErrors.fromTransport("Deepgram", false, HttpException(false, "GET /x?key=$key"), listOf(key)).detail.contains(key))
    }

    @Test
    fun redactsKnownSecretShapes() {
        val s = "key sk-proj-abcdefghij1234 and sk-or-v1-0123456789abcdef plus gsk_abcDEF123 AIzaSyA-bc_def xai-abcd1234 " +
            "Authorization: Bearer abc.def-123 / Token 0123456789abcdef"
        val r = SttErrors.redact(s)
        for (leak in listOf("abcdefghij1234", "0123456789abcdef", "abcDEF123", "SyA-bc_def", "abcd1234", "abc.def-123")) {
            assertFalse("leaked $leak in $r", r.contains(leak))
        }
        assertTrue(r.contains("Bearer [redacted]"))
        assertTrue(r.contains("Token [redacted]"))
        assertTrue("too short to be a key", SttErrors.redact("sk-abc").contains("sk-abc"))
        assertEquals("Token limit reached for this request", SttErrors.redact("Token limit reached for this request"))
        assertEquals("task-based desk-1234567", SttErrors.redact("task-based desk-1234567"))
    }

    private val key = "dg3f9a1c77b25e0d84aa6c1e"

    @Test
    fun configuredKeyIsRedactedWithoutAKnownPrefix() {
        val body = "{\"err\":\"Invalid credentials $key\"}"
        assertTrue("patterns alone cannot see it", classify("Deepgram", 401, body).detail.contains(key))
        val e = SttErrors.classify("Deepgram", null, false, 401, body, listOf(key))
        assertFalse(e.detail.contains(key) || e.userMessage.contains(key) || e.message!!.contains(key))
        assertTrue(e.detail.contains("[redacted]"))
        assertFalse(SttErrors.redact("k=" + SttPrompt.percentEncode("a key/with+odd=chars"), listOf("a key/with+odd=chars")).contains("odd"))
        // both encoder flavours: the batch one keeps `!*'()`, the streaming one escapes them
        assertFalse(SttErrors.redact("k=key%21%28x%29secret", listOf("key!(x)secret")).contains("secret"))
        assertFalse(SttErrors.redact("k=key!(x)secret", listOf("key!(x)secret")).contains("secret"))
        // secrets under 3 chars never match; the longer of two overlapping secrets wins
        assertEquals("abc abc", SttErrors.redact("abc abc", listOf("abc")))
        assertEquals("xx [redacted] yy", SttErrors.redact("xx 12345678-abcd yy", listOf("12345678", "12345678-abcd")))
    }

    @Test
    fun shortSecretIsRedactedOnlyInCredentialContext() {
        val k = "k9x2Q" // 5 characters: below the literal-match minimum
        val e = SttErrors.classify("Custom", null, true, 401, "bad credentials: Bearer $k rejected", listOf(k))
        assertFalse(e.detail, e.detail.contains(k))
        assertTrue(e.detail, e.detail.contains("Bearer [redacted]"))
        assertEquals(
            "HTTP 401: GET /v1/x?key=[redacted]&b=1 failed",
            SttErrors.classify("Custom", null, true, 401, "GET /v1/x?key=$k&b=1 failed", listOf(k)).detail,
        )
        for (ctx in listOf("API_KEY=", "Token=", "x-api-key: ", "Api-Key: ", "AUTHORIZATION: ", "token ", "\"key\": \"")) {
            val r = SttErrors.redact("sent $ctx$k ok", listOf(k))
            assertFalse("$ctx -> $r", r.contains(k))
        }
        assertEquals("the k9x2Q word", SttErrors.redact("the k9x2Q word", listOf(k)))
        assertEquals("key=k9x2Qz and key=ak9x2Q", SttErrors.redact("key=k9x2Qz and key=ak9x2Q", listOf(k)))
        assertEquals("monkey business k9x2Q", SttErrors.redact("monkey business k9x2Q", listOf(k)))
        assertEquals("Bearer [redacted]", SttErrors.redact("Bearer other", listOf(k)))
        assertEquals("failed with key=[redacted].", SttErrors.redact("failed with key=$k.", listOf(k)))
        assertEquals("key=ab", SttErrors.redact("key=ab", listOf("ab")))
    }

    @Test
    fun shortSecretRedactionIsSafeOnNonAsciiAndEdges() {
        val k = "k9x2Q"
        assertEquals("Ünï cödé → key=[redacted] ✓ Bearer [redacted]", SttErrors.redact("Ünï cödé → key=k9x2Q ✓ Bearer k9x2Q", listOf(k)))
        assertEquals("key=[redacted]", SttErrors.redact("key=k9x2Q", listOf(k)))
        assertEquals("key=", SttErrors.redact("key=", listOf(k)))
        assertEquals("Bearer ", SttErrors.redact("Bearer ", listOf(k)))
        assertEquals("{\"key\":\"[redacted]\"}", SttErrors.redact("{\"key\":\"k9x2Q\"}", listOf(k)))
        assertEquals("key=[redacted]", SttErrors.redact("key=k9x2Qab", listOf(k, "k9x2Qab")))
    }

    @Test
    fun percentEncodedHexMatchesInEitherCase() {
        val raw = "a/b+c=d key/with+odd=chars"
        val enc = SttPrompt.percentEncode(raw)
        assertTrue(enc, enc.contains("%2F"))
        val lower = Regex("%[0-9A-F]{2}").replace(enc) { it.value.lowercase() }
        assertTrue(lower != enc)
        for (form in listOf(enc, lower)) {
            assertEquals("GET /x?token=[redacted]&y=1", SttErrors.redact("GET /x?token=$form&y=1", listOf(raw)))
        }
        assertEquals("k=[redacted]", SttErrors.redact("k=" + enc.replaceFirst("%2F", "%2f"), listOf(raw)))
    }

    @Test
    fun keyCutByTheLengthBoundCannotSurvive() {
        // Redaction runs before truncation, so a key straddling the 500-char cut is gone.
        val body = "x".repeat(490) + key
        val e = SttErrors.classify("Mistral", null, false, 500, body, listOf(key))
        assertFalse(e.detail.contains(key.substring(0, 6)))
    }

    @Test
    fun scrubRemovesSecretsFromEveryText() {
        val e = SttException(C.OTHER, "msg with $key", "detail $key", 500)
        val s = SttErrors.scrub(e, listOf(key))
        assertFalse(s.userMessage.contains(key))
        assertFalse(s.detail.contains(key))
        assertEquals(C.OTHER, s.code)
        assertEquals(500, s.status)
        val clean = SttException(C.OTHER, "msg", "detail")
        assertSame(clean, SttErrors.scrub(clean, listOf(key)))
        assertSame(e, SttErrors.scrub(e, emptyList()))
    }

    @Test
    fun invalidApiKeySignalVariants() {
        for (b in listOf("invalid api key", "Invalid_API_Key", "invalid-x-api-key", "invalid api_key", "invalidapikey")) {
            assertEquals(b, C.AUTH_FAILED, code(400, b))
        }
        assertEquals(C.BAD_REQUEST, code(400, "invalid request"))
    }
}
