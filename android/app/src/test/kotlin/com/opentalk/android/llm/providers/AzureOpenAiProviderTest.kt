package com.opentalk.android.llm.providers

import com.opentalk.android.api.HttpBody
import com.opentalk.android.llm.LlmDeadline
import com.opentalk.android.model.LlmError
import com.opentalk.android.testing.FakeHttpTransport
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AzureOpenAiProviderTest {
    private val ok = """{"choices":[{"message":{"role":"assistant","content":"Hello, world."}}]}"""
    private val unsupportedTemp = """{"error":{"code":"unsupported_parameter","message":"Unsupported parameter: 'max_tokens' is not supported with this model. Use 'max_completion_tokens' instead."}}"""

    private fun az(
        deployment: String = "cleanup",
        model: String = deployment,
        version: String = "2024-10-21",
        maxTokens: Int = 300,
    ) = AzureCall("https://res.openai.azure.com", deployment, model, version, "KEY123456", "SYS", "USR", maxTokens)

    private fun bodyOf(t: FakeHttpTransport, i: Int) = Json.parseToJsonElement((t.requests[i].body as HttpBody.Bytes).bytes.decodeToString()).jsonObject

    @Test
    fun endpointNormalisation() {
        assertEquals("https://res.openai.azure.com", AzureOpenAiProvider.normalizeEndpoint("res.openai.azure.com"))
        assertEquals("https://res.openai.azure.com", AzureOpenAiProvider.normalizeEndpoint("  https://res.openai.azure.com/// "))
        assertEquals("https://res.openai.azure.com", AzureOpenAiProvider.normalizeEndpoint("HTTPS://res.openai.azure.com"))
        assertNull("plain http is refused", AzureOpenAiProvider.normalizeEndpoint("http://res.openai.azure.com"))
        assertNull(AzureOpenAiProvider.normalizeEndpoint(""))
        assertNull(AzureOpenAiProvider.normalizeEndpoint("https://"))
        assertNull(AzureOpenAiProvider.normalizeEndpoint("ftp://x"))
    }

    @Test
    fun uriEncoding() {
        assertEquals("a%20b%2Fc%3A1~", AzureOpenAiProvider.uriEncode("a b/c:1~"))
        assertEquals("my%20dep", AzureOpenAiProvider.uriEncode("my dep"))
        assertEquals("%C3%A9", AzureOpenAiProvider.uriEncode("é"))
        assertEquals("AZaz09-_.~", AzureOpenAiProvider.uriEncode("AZaz09-_.~"))
    }

    @Test
    fun classicShapeGolden() {
        val b = AzureOpenAiProvider.build(az(deployment = "my dep", model = "gpt-4.1-mini"))
        assertEquals("https://res.openai.azure.com/openai/deployments/my%20dep/chat/completions?api-version=2024-10-21", b.url)
        assertEquals(mapOf("api-key" to "KEY123456"), b.headers)
        assertBody(
            """{"messages":[{"role":"system","content":"SYS"},{"role":"user","content":"USR"}],"temperature":0,"max_tokens":300}""",
            b.body,
        )
    }

    @Test
    fun reasoningShapeGolden() {
        val b = AzureOpenAiProvider.build(az(model = "gpt-5-mini", version = "2025-04-01-preview"))
        assertBody(
            """{"messages":[{"role":"system","content":"SYS"},{"role":"user","content":"USR"}],"max_completion_tokens":4096,"reasoning_effort":"minimal"}""",
            b.body,
        )
        // a bigger budget is kept
        assertEquals("9000", AzureOpenAiProvider.build(az(model = "gpt-5-mini", maxTokens = 9000)).body["max_completion_tokens"].toString())
    }

    @Test
    fun reasoningEffortDependsOnApiVersionAndModel() {
        assertFalse("reasoning_effort" in AzureOpenAiProvider.build(az(model = "gpt-5-mini", version = "2024-10-21")).body)
        assertEquals("\"minimal\"", AzureOpenAiProvider.build(az(model = "gpt-5-mini", version = "preview")).body["reasoning_effort"].toString())
        assertEquals("\"low\"", AzureOpenAiProvider.build(az(model = "gpt-5.5", version = "v1")).body["reasoning_effort"].toString())
        val o = AzureOpenAiProvider.build(az(model = "o3-mini", version = "2025-04-01-preview")).body
        assertFalse("reasoning_effort" in o)
        assertEquals("4096", o["max_completion_tokens"].toString())
        assertFalse("temperature" in o || "max_tokens" in o)
    }

    @Test
    fun responseParsing() {
        assertEquals("Hello, world.", AzureOpenAiProvider.parse(json(ok), "k"))
        assertEquals("ab", AzureOpenAiProvider.parse(json("""{"choices":[{"message":{"content":[{"text":"a"},{"text":"b"}]}}]}"""), "k"))
        assertEquals(LlmError.InvalidOutput("empty completion"), llmError { AzureOpenAiProvider.parse(json("""{"choices":[{"message":{"content":"  "}}]}"""), "k") })
        assertEquals(LlmError.Http(429, "slow"), llmError { AzureOpenAiProvider.parse(json("""{"error":{"code":429,"message":"slow"}}"""), "k") })
    }

    @Test
    fun blamesRules() {
        fun e(body: String) = AzureOpenAiProvider.ParamError(body)
        assertTrue(e(unsupportedTemp).blames("temperature", "max_tokens"))
        assertFalse(e("""{"error":{"code":"unsupported_parameter","message":"Unsupported parameter: 'temperature'"}}""").blames("max_completion_tokens"))
        // the stock gpt-5 message mentions both fields (it tells you to use max_completion_tokens instead)
        assertTrue(e(unsupportedTemp).blames("max_completion_tokens"))
        // a JSON code that is not a shape problem does not count even if the message names the field
        assertFalse(e("""{"error":{"code":"invalid_value","message":"max_tokens is too large"}}""").blames("max_tokens"))
        // a param that names another field does not count
        assertFalse(e("""{"error":{"code":"unsupported_parameter","param":"stop","message":"temperature"}}""").blames("temperature"))
        assertTrue(e("""{"error":{"code":"unsupported_parameter","param":"temperature","message":"x"}}""").blames("temperature"))
        // generic code needs the "unrecognized request argument" wording
        assertTrue(e("""{"error":{"code":"BadRequest","message":"Unrecognized request argument supplied: max_tokens"}}""").blames("max_tokens"))
        assertFalse(e("""{"error":{"code":"BadRequest","message":"max_tokens bad"}}""").blames("max_tokens"))
        // no code: substring
        assertTrue(e("""{"error":{"message":"Unrecognized request argument supplied: reasoning_effort"}}""").blames("reasoning_effort"))
        assertTrue(e("temperature is not allowed").blames("temperature"))
        assertFalse(e("content filter").blames("temperature"))
    }

    @Test
    fun shapeSwitchRules() {
        assertEquals(true, AzureOpenAiProvider.shapeSwitch(400, unsupportedTemp, triedReasoning = false))
        assertNull(AzureOpenAiProvider.shapeSwitch(500, unsupportedTemp, false))
        assertNull(AzureOpenAiProvider.shapeSwitch(400, """{"error":{"message":"content filter"}}""", true))
        assertEquals(
            false,
            AzureOpenAiProvider.shapeSwitch(400, """{"error":{"message":"Unrecognized request argument supplied: max_completion_tokens"}}""", true),
        )
        assertTrue(AzureOpenAiProvider.rejectsReasoningEffort(400, """{"error":{"code":"unsupported_parameter","param":"reasoning_effort","message":"nope"}}"""))
        assertFalse(AzureOpenAiProvider.rejectsReasoningEffort(500, "reasoning_effort"))
    }

    @Test
    fun happyPathMakesOneRequest() = runTest {
        val t = FakeHttpTransport().enqueue(FakeHttpTransport.json(200, ok))
        assertEquals("Hello, world.", AzureOpenAiProvider.complete(t, az(), LlmDeadline(5_000)))
        assertEquals(1, t.requests.size)
        assertEquals("POST", t.requests[0].method)
        assertEquals("KEY123456", t.requests[0].headers["api-key"])
        assertFalse(t.requests[0].headers.containsKey("Authorization"))
    }

    @Test
    fun unsupportedParameterRetriesWithTheReasoningShape() = runTest {
        val t = FakeHttpTransport()
            .enqueue(FakeHttpTransport.json(400, unsupportedTemp))
            .enqueue(FakeHttpTransport.json(200, ok))
        assertEquals("Hello, world.", AzureOpenAiProvider.complete(t, az(deployment = "cleanup"), LlmDeadline(5_000)))
        assertEquals(2, t.requests.size)
        val first = bodyOf(t, 0)
        val second = bodyOf(t, 1)
        assertEquals("0", first["temperature"].toString())
        assertTrue("temperature" !in second && "max_tokens" !in second)
        assertEquals("4096", second["max_completion_tokens"].toString())
    }

    @Test
    fun theRetryHappensOnceAndOnlyForShapeErrors() = runTest {
        val persistent = FakeHttpTransport().apply { default = { FakeHttpTransport.json(400, unsupportedTemp) } }
        val e = llmError { AzureOpenAiProvider.complete(persistent, az(), LlmDeadline(5_000)) }
        assertTrue(e is LlmError.Http && e.status == 400)
        assertEquals(2, persistent.requests.size)

        val unrelated = FakeHttpTransport().apply { default = { FakeHttpTransport.json(400, """{"error":{"message":"content filter"}}""") } }
        assertTrue(llmError { AzureOpenAiProvider.complete(unrelated, az(), LlmDeadline(5_000)) } is LlmError.Http)
        assertEquals(1, unrelated.requests.size)

        val server = FakeHttpTransport().apply { default = { FakeHttpTransport.json(500, "temperature") } }
        assertTrue(llmError { AzureOpenAiProvider.complete(server, az(), LlmDeadline(5_000)) } is LlmError.Http)
        assertEquals(1, server.requests.size)
    }

    @Test
    fun reasoningShapeRejectedFallsBackToClassicOnce() = runTest {
        val t = FakeHttpTransport()
            .enqueue(FakeHttpTransport.json(400, """{"error":{"message":"Unrecognized request argument supplied: max_completion_tokens"}}"""))
            .enqueue(FakeHttpTransport.json(200, ok))
        // an o-series looking deployment that is really a classic model
        assertEquals("Hello, world.", AzureOpenAiProvider.complete(t, az(deployment = "o3-proxy"), LlmDeadline(5_000)))
        assertEquals(2, t.requests.size)
        assertTrue("max_completion_tokens" in bodyOf(t, 0))
        assertTrue("max_tokens" in bodyOf(t, 1) && "max_completion_tokens" !in bodyOf(t, 1))
    }

    @Test
    fun rejectedReasoningEffortIsDroppedOnce() = runTest {
        val t = FakeHttpTransport()
            .enqueue(FakeHttpTransport.json(400, """{"error":{"message":"Unrecognized request argument supplied: reasoning_effort"}}"""))
            .enqueue(FakeHttpTransport.json(200, ok))
        val call = az(deployment = "gpt-5-mini", version = "2025-04-01-preview")
        assertEquals("Hello, world.", AzureOpenAiProvider.complete(t, call, LlmDeadline(5_000)))
        assertEquals(2, t.requests.size)
        assertEquals("\"minimal\"", bodyOf(t, 0)["reasoning_effort"].toString())
        val second = bodyOf(t, 1)
        assertFalse("reasoning_effort" in second)
        assertEquals("4096", second["max_completion_tokens"].toString())
        assertFalse("temperature" in second || "max_tokens" in second)
    }

    @Test
    fun persistentReasoningEffortRejectionStopsAfterTwoRequests() = runTest {
        val t = FakeHttpTransport().apply {
            default = { FakeHttpTransport.json(400, """{"error":{"code":"unsupported_parameter","param":"reasoning_effort","message":"nope"}}""") }
        }
        val e = llmError { AzureOpenAiProvider.complete(t, az(deployment = "gpt-5-mini", version = "2025-04-01-preview"), LlmDeadline(5_000)) }
        assertEquals(LlmError.Http(400, "nope"), e)
        assertEquals(2, t.requests.size)
    }

    @Test
    fun anExpiredDeadlineIsATimeoutBeforeAnyRequest() = runTest {
        val t = FakeHttpTransport()
        var now = 0L
        val deadline = LlmDeadline(100) { now }
        now = 100
        assertEquals(LlmError.Timeout, llmError { AzureOpenAiProvider.complete(t, az(), deadline) })
        assertEquals(0, t.requests.size)
    }

    @Test
    fun theRetryUsesTheRemainingTime() = runTest {
        var now = 0L
        val deadline = LlmDeadline(1_000) { now }
        val t = FakeHttpTransport()
            .enqueue { now += 400; FakeHttpTransport.json(400, unsupportedTemp) }
            .enqueue(FakeHttpTransport.json(200, ok))
        AzureOpenAiProvider.complete(t, az(), deadline)
        assertEquals(1_000L, t.requests[0].timeoutMs)
        assertEquals(600L, t.requests[1].timeoutMs)
    }
}
