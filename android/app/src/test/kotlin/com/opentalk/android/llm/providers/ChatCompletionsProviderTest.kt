package com.opentalk.android.llm.providers

import com.opentalk.android.model.LlmError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatCompletionsProviderTest {
    @Test
    fun endpointForms() {
        assertEquals("https://api.groq.com/openai/v1/chat/completions", ChatCompletionsProvider.endpoint("https://api.groq.com/openai/v1"))
        assertEquals("http://lan:8080/v1/chat/completions", ChatCompletionsProvider.endpoint("http://lan:8080/v1/"))
        assertEquals("http://lan/v1/chat/completions", ChatCompletionsProvider.endpoint("http://lan/v1/chat/completions"))
    }

    @Test
    fun gptOssGetsLowReasoningEffortAndKeepsTemperature() {
        val b = ChatCompletionsProvider.build(call("openai/gpt-oss-20b", "https://api.groq.com/openai/v1"))
        assertEquals("https://api.groq.com/openai/v1/chat/completions", b.url)
        assertEquals(mapOf("Authorization" to "Bearer sk-test-key-12345"), b.headers)
        assertBody(
            """{"model":"openai/gpt-oss-20b","messages":[{"role":"system","content":"SYS"},{"role":"user","content":"USR"}],
               "max_tokens":1024,"temperature":0,"reasoning_effort":"low"}""",
            b.body,
        )
    }

    @Test
    fun openRouterDisablesReasoningAndSendsAttributionHeaders() {
        val b = ChatCompletionsProvider.build(call("google/gemma-4-31b-it:free", "https://openrouter.ai/api/v1", openRouter = true, maxTokens = 3000))
        assertEquals("https://openrouter.ai/api/v1/chat/completions", b.url)
        assertEquals(
            mapOf(
                "Authorization" to "Bearer sk-test-key-12345",
                "HTTP-Referer" to "https://github.com/ErsatzHitman/opentalk",
                "X-Title" to "OpenTalk",
            ),
            b.headers,
        )
        assertBody(
            """{"model":"google/gemma-4-31b-it:free","messages":[{"role":"system","content":"SYS"},{"role":"user","content":"USR"}],
               "max_tokens":3000,"temperature":0,"reasoning":{"enabled":false}}""",
            b.body,
        )
    }

    @Test
    fun gptOssOnOpenRouterUsesEffortNotTheToggle() {
        val b = ChatCompletionsProvider.build(call("openai/gpt-oss-120b", openRouter = true))
        assertEquals("\"low\"", b.body["reasoning_effort"].toString())
        assertFalse("reasoning" in b.body)
    }

    @Test
    fun customWithoutKeyHasNoAuthorizationHeader() {
        val b = ChatCompletionsProvider.build(call("llama-3", "http://192.168.1.5:8080/v1", key = ""))
        assertTrue(b.headers.isEmpty())
        assertFalse("reasoning" in b.body)
        assertFalse("reasoning_effort" in b.body)
    }

    @Test
    fun reasoningModelsOnChatEndpointsOmitTemperature() {
        val b = ChatCompletionsProvider.build(call("openai/gpt-5-mini"))
        assertFalse("temperature" in b.body)
        assertEquals(1024, b.body["max_tokens"].toString().toInt())
    }

    @Test
    fun maxTokensHasAFloorOf1024() {
        assertEquals("1024", ChatCompletionsProvider.build(call("m", maxTokens = 256)).body["max_tokens"].toString())
        assertEquals("5000", ChatCompletionsProvider.build(call("m", maxTokens = 5000)).body["max_tokens"].toString())
    }

    @Test
    fun parsesStringAndPartContent() {
        assertEquals("Hello.", ChatCompletionsProvider.parse(json("""{"choices":[{"message":{"role":"assistant","content":"Hello."}}]}"""), "k"))
        assertEquals(
            "Hello, world.",
            ChatCompletionsProvider.parse(json("""{"choices":[{"message":{"content":[{"type":"text","text":"Hello"},{"type":"text","text":", world."}]}}]}"""), "k"),
        )
    }

    @Test
    fun embeddedErrorCountsOnlyWithoutChoices() {
        assertEquals(
            LlmError.Http(402, "no credits"),
            llmError { ChatCompletionsProvider.parse(json("""{"error":{"code":402,"message":"no credits"}}"""), "k") },
        )
        assertEquals("fine", ChatCompletionsProvider.parse(json("""{"choices":[{"message":{"content":"fine"}}],"error":null}"""), "k"))
        // choices present: the error is ignored, the empty content is what fails
        assertEquals(
            LlmError.InvalidOutput("empty completion (length)"),
            llmError { ChatCompletionsProvider.parse(json("""{"choices":[{"message":{"content":""},"finish_reason":"length"}],"error":{"message":"x"}}"""), "k") },
        )
    }

    @Test
    fun emptyCompletion() {
        assertEquals(
            LlmError.InvalidOutput("empty completion (stop)"),
            llmError { ChatCompletionsProvider.parse(json("""{"choices":[{"message":{"content":null},"finish_reason":"stop"}]}"""), "k") },
        )
        assertEquals(
            LlmError.InvalidOutput("empty completion (no text in response)"),
            llmError { ChatCompletionsProvider.parse(json("{}"), "k") },
        )
    }
}
