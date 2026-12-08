package com.opentalk.android.stt.providers

import com.opentalk.android.api.HttpResponse
import com.opentalk.android.api.SttProvider
import com.opentalk.android.model.OtConfig
import com.opentalk.android.model.SttErrorCode
import com.opentalk.android.model.SttException
import com.opentalk.android.model.Transcript
import com.opentalk.android.stt.SttTestSupport
import com.opentalk.android.stt.SttTestSupport.creds
import com.opentalk.android.stt.SttTestSupport.opts
import com.opentalk.android.testing.FakeHttpTransport
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ResponseParsingTest {
    private val wav = SttTestSupport.wav
    private val cfg = OtConfig()

    private fun ok(body: String, vararg headers: Pair<String, String>) = FakeHttpTransport.json(200, body, headers.toMap())

    private fun transcribe(provider: (FakeHttpTransport) -> SttProvider, response: HttpResponse, model: String = "m"): Transcript {
        val http = FakeHttpTransport().enqueue(response)
        return runBlocking { provider(http).transcribe(wav, opts(model), creds("key-12345678"), cfg) }
    }

    private fun fails(provider: (FakeHttpTransport) -> SttProvider, response: HttpResponse, model: String = "m"): SttException = try {
        transcribe(provider, response, model)
        throw AssertionError("expected an SttException")
    } catch (e: SttException) {
        e
    }

    // ---- JSON `text` providers ---------------------------------------------------------------------------------

    @Test
    fun everyTextProviderParsesTheTextField() {
        val cases: List<Pair<(FakeHttpTransport) -> SttProvider, String>> = listOf(
            { h: FakeHttpTransport -> OpenAiProvider(h) } to "openai",
            { h: FakeHttpTransport -> GroqProvider(h) } to "groq",
            { h: FakeHttpTransport -> XaiProvider(h) } to "xai",
            { h: FakeHttpTransport -> MistralProvider(h) } to "mistral",
            { h: FakeHttpTransport -> TinfoilProvider(h) } to "tinfoil",
        )
        for ((make, wire) in cases) {
            val t = transcribe(make, ok("""{"text":"one","language":" en "}"""))
            assertEquals(wire, "one", t.text)
            assertEquals(wire, "en", t.detectedLanguage)
            assertEquals(wire, wire, t.provider)
        }
    }

    @Test
    fun aMissingOrNonStringTextIsAnUnexpectedResponseWithoutTheBody() {
        for (body in listOf("""{"language":"en"}""", """{"text":5}""", """{"text":null}""", "[]", "not json", "")) {
            val e = fails({ OpenAiProvider(it) }, ok(body))
            assertEquals(body, SttErrorCode.OTHER, e.code)
            assertEquals("OpenAI returned an unexpected response.", e.userMessage)
            assertFalse(e.detail, e.detail.contains("not json"))
        }
    }

    @Test
    fun customUsesTheSelfHostedWordingForABadBody() {
        val http = FakeHttpTransport().enqueue(ok("""{"oops":1}"""))
        val c = OtConfig(stt = com.opentalk.android.model.SttConfig(customBaseUrl = "http://localhost:8080/v1"))
        val e = try {
            runBlocking { CustomProvider(http).transcribe(wav, opts("m"), creds(null), c) }
            throw AssertionError("expected failure")
        } catch (e: SttException) {
            e
        }
        assertEquals("Your server returned an unexpected response.", e.userMessage)
        assertEquals("no `text` field (keys: oops)", e.detail)
    }

    // ---- OpenAI JSON / SSE -------------------------------------------------------------------------------------

    @Test
    fun openAiSseDeltasAreConcatenated() {
        val sse = """
            data: {"type":"transcript.text.delta","delta":"Hello"}

            data: {"type":"transcript.text.delta","delta":" there"}

            data: [DONE]
        """.trimIndent()
        val resp = HttpResponse(200, mapOf("content-type" to "text/event-stream"), sse.toByteArray())
        assertEquals("Hello there", transcribe({ OpenAiProvider(it) }, resp).text)
    }

    @Test
    fun openAiSseDoneEventWinsOverDeltas() {
        val sse = listOf(
            """data: {"type":"transcript.text.delta","delta":"Hel"}""",
            """data: {"type":"transcript.text.segment","text":"lo"}""",
            """data: {"type":"transcript.text.done","text":"Hello, world."}""",
            "data: [DONE]",
        ).joinToString("\n\n")
        // detected by the body alone (no event-stream content type)
        val resp = HttpResponse(200, mapOf("content-type" to "application/json"), sse.toByteArray())
        assertEquals("Hello, world.", transcribe({ OpenAiProvider(it) }, resp).text)
    }

    @Test
    fun openAiSseSegmentsAndGarbageLines() {
        val sse = "event: x\ndata: {\"type\":\"transcript.text.segment\",\"text\":\"One. \"}\ndata: not-json\n" +
            "data: {\"type\":\"transcript.text.segment\",\"text\":\"Two.\"}\ndata: {\"type\":\"other\"}\n"
        assertEquals("One. Two.", OpenAiCompatEngine.parseSse(sse))
        assertEquals("", OpenAiCompatEngine.parseSse(""))
        // [DONE] finalises: deltas after it do not change the text
        assertEquals("a", OpenAiCompatEngine.parseSse("data: {\"type\":\"transcript.text.delta\",\"delta\":\"a\"}\ndata: [DONE]\ndata: {\"type\":\"transcript.text.delta\",\"delta\":\"b\"}"))
    }

    @Test
    fun isEventStreamDetection() {
        fun r(ct: String?, body: String) = HttpResponse(200, if (ct == null) emptyMap() else mapOf("content-type" to ct), body.toByteArray())
        assertTrue(OpenAiCompatEngine.isEventStream(r("text/event-stream; charset=utf-8", "")))
        assertTrue(OpenAiCompatEngine.isEventStream(r("application/json", "  \n data: {}")))
        assertFalse(OpenAiCompatEngine.isEventStream(r("application/json", """{"text":"data: x"}""")))
        assertFalse(OpenAiCompatEngine.isEventStream(r(null, "{}")))
    }

    // ---- Gemini ------------------------------------------------------------------------------------------------

    @Test
    fun geminiOutputTextWins() {
        val t = transcribe({ GeminiProvider(it) }, ok("""{"status":"completed","output_text":"Hello there.","steps":[{"content":[{"type":"text","text":"ignored"}]}]}"""))
        assertEquals("Hello there.", t.text)
    }

    @Test
    fun geminiStepsAreJoinedWithASpaceWhenOutputTextIsBlank() {
        val body = """{"output_text":"  ","steps":[{"content":[{"type":"thought","text":"hmm"},{"type":"text","text":"Hello"}]},{"content":[{"type":"text","text":"world"}]},{"type":"x"}]}"""
        assertEquals("Hello world", transcribe({ GeminiProvider(it) }, ok(body)).text)
        assertEquals("", transcribe({ GeminiProvider(it) }, ok("""{"status":"completed"}""")).text)
    }

    @Test
    fun geminiNonCompletedStatusFails() {
        val e = fails({ GeminiProvider(it) }, ok("""{"status":"failed","error":{"message":"bad audio key-12345678"},"output_text":"partial"}"""))
        assertEquals(SttErrorCode.OTHER, e.code)
        assertEquals("Gemini transcription failed: bad audio [redacted]", e.userMessage)
        val e2 = fails({ GeminiProvider(it) }, ok("""{"status":"in_progress","output_text":"partial"}"""))
        assertEquals("Gemini transcription did not complete (status: in_progress)", e2.userMessage)
        // an empty status is ignored
        assertEquals("ok", transcribe({ GeminiProvider(it) }, ok("""{"status":"","output_text":"ok"}""")).text)
    }

    // ---- Deepgram ----------------------------------------------------------------------------------------------

    @Test
    fun deepgramReadsTheFirstAlternativeAndTheDetectedLanguage() {
        val t = transcribe(
            { DeepgramProvider(it) },
            ok("""{"results":{"channels":[{"detected_language":"de","alternatives":[{"transcript":"Hallo"},{"transcript":"x"}]}]}}"""),
        )
        assertEquals("Hallo", t.text)
        assertEquals("de", t.detectedLanguage)
        assertNull(transcribe({ DeepgramProvider(it) }, ok("""{"results":{"channels":[{"alternatives":[{"transcript":""}]}]}}""")).detectedLanguage)
    }

    @Test
    fun deepgramMissingTranscriptIsABadResponse() {
        for (body in listOf("""{"results":{"channels":[]}}""", """{"results":{"channels":[{"alternatives":[]}]}}""", "{}")) {
            val e = fails({ DeepgramProvider(it) }, ok(body))
            assertEquals(body, "Deepgram returned an unexpected response.", e.userMessage)
        }
    }

    // ---- OpenRouter --------------------------------------------------------------------------------------------

    @Test
    fun openRouterContentStringArrayAndEmptyReplies() {
        val openRouter = { h: FakeHttpTransport -> OpenRouterProvider(h) }
        assertEquals("Hello world", transcribe(openRouter, ok("""{"choices":[{"message":{"content":[{"type":"text","text":"Hello "},{"type":"text","text":"world"},{"type":"image"}]}}]}""")).text)
        assertEquals("", transcribe(openRouter, ok("""{"choices":[{"message":{"content":null,"reasoning":"..."}}]}""")).text)
        assertEquals("", transcribe(openRouter, ok("""{"choices":[{"message":{}}]}""")).text)
        assertEquals(SttErrorCode.OTHER, fails(openRouter, ok("""{"choices":[]}""")).code)
        assertEquals("OpenRouter returned an unexpected response.", fails(openRouter, ok("""{"choices":[{"message":{"content":5}}]}""")).userMessage)
        assertEquals("OpenRouter returned an unexpected response.", fails(openRouter, ok("{}")).userMessage)
    }

    @Test
    fun openRouterAppliesCleanTranscript() {
        val openRouter = { h: FakeHttpTransport -> OpenRouterProvider(h) }
        assertEquals("Hello there.", transcribe(openRouter, ok("""{"choices":[{"message":{"content":"Here is the transcription:\n\n\"Hello there.\""}}]}""")).text)
        assertEquals("", transcribe(openRouter, ok("""{"choices":[{"message":{"content":"(No output)"}}]}""")).text)
    }

    @Test
    fun openRouterEmbeddedErrorWithHttp200IsClassifiedByItsCode() {
        val openRouter = { h: FakeHttpTransport -> OpenRouterProvider(h) }
        val e = fails(openRouter, ok("""{"error":{"code":429,"message":"Rate limit exceeded for key-12345678"}}"""))
        assertEquals(SttErrorCode.RATE_LIMITED, e.code)
        assertEquals(429, e.status)
        assertEquals("OpenRouter rate-limited the request. Wait a moment and try again.", e.userMessage)
        assertEquals("HTTP 429 in body: Rate limit exceeded for [redacted]", e.detail)
        // a missing / out-of-range code is a 502
        val e2 = fails(openRouter, ok("""{"error":{"message":"upstream down"}}"""))
        assertEquals(SttErrorCode.UNAVAILABLE, e2.code)
        assertEquals(502, e2.status)
        assertEquals(SttErrorCode.UNAVAILABLE, fails(openRouter, ok("""{"error":{"code":200,"message":"x"}}""")).code)
        assertEquals(SttErrorCode.AUTH_FAILED, fails(openRouter, ok("""{"error":{"code":401,"message":"User not found."}}""")).code)
        // `"error": null` is not an error
        assertEquals("fine", transcribe(openRouter, ok("""{"error":null,"choices":[{"message":{"content":"fine"}}]}""")).text)
    }

    // ---- HTTP errors and transport failures at provider level --------------------------------------------------

    private val allProviders: List<Pair<String, (FakeHttpTransport) -> SttProvider>> = listOf(
        "OpenAI" to { h: FakeHttpTransport -> OpenAiProvider(h) },
        "Groq" to { h: FakeHttpTransport -> GroqProvider(h) },
        "xAI" to { h: FakeHttpTransport -> XaiProvider(h) },
        "Mistral" to { h: FakeHttpTransport -> MistralProvider(h) },
        "Gemini" to { h: FakeHttpTransport -> GeminiProvider(h) },
        "Deepgram" to { h: FakeHttpTransport -> DeepgramProvider(h) },
        "Tinfoil" to { h: FakeHttpTransport -> TinfoilProvider(h) },
        "OpenRouter" to { h: FakeHttpTransport -> OpenRouterProvider(h) },
    )

    @Test
    fun everyProviderClassifiesHttpErrorsAndRedactsTheKey() {
        for ((name, make) in allProviders) {
            val e = fails(make, FakeHttpTransport.json(401, """{"error":"bad key key-12345678"}""", mapOf("x-request-id" to "req_9")))
            assertEquals(name, SttErrorCode.AUTH_FAILED, e.code)
            assertEquals("$name rejected your API key.", e.userMessage)
            assertEquals(401, e.status)
            assertEquals(name, "HTTP 401: {\"error\":\"bad key [redacted]\"} (request id req_9)", e.detail)
            assertEquals("$name is having problems right now. Try again shortly.", fails(make, FakeHttpTransport.json(503, "x")).userMessage)
            assertEquals("This recording is too large for $name.", fails(make, FakeHttpTransport.json(413, "x")).userMessage)
        }
    }

    @Test
    fun everyProviderMapsTransportFailures() {
        for ((name, make) in allProviders) {
            for (timeout in listOf(true, false)) {
                val http = FakeHttpTransport().enqueueFailure(timeout, "boom key-12345678")
                val e = try {
                    runBlocking { make(http).transcribe(wav, opts("m"), creds("key-12345678"), cfg) }
                    throw AssertionError("expected failure")
                } catch (e: SttException) {
                    e
                }
                if (timeout) {
                    assertEquals(name, SttErrorCode.TIMEOUT, e.code)
                    assertEquals("$name took too long to respond.", e.userMessage)
                } else {
                    assertEquals(name, SttErrorCode.UNREACHABLE, e.code)
                    assertEquals("Couldn't reach $name. Check your connection.", e.userMessage)
                }
                assertFalse(name, e.detail.contains("key-12345678"))
            }
        }
    }

    @Test
    fun customUsesYourServerWordingAndOnlyKnows404AsModelWithASignal() {
        val c = OtConfig(stt = com.opentalk.android.model.SttConfig(customBaseUrl = "http://localhost:8080/v1"))
        fun call(status: Int, body: String): SttException {
            val http = FakeHttpTransport().enqueue(FakeHttpTransport.json(status, body))
            return try {
                runBlocking { CustomProvider(http).transcribe(wav, opts("whisper-1"), creds("ck-12345678"), c) }
                throw AssertionError("expected failure")
            } catch (e: SttException) {
                e
            }
        }
        assertEquals("Your server rejected the API key.", call(401, "").userMessage)
        assertEquals(SttErrorCode.OTHER, call(404, "page not found").code)
        assertEquals(SttErrorCode.MODEL_NOT_FOUND, call(404, "model whisper-1 does not exist").code)
        assertEquals("Your server took too long to respond.", call(504, "").userMessage)
    }
}
