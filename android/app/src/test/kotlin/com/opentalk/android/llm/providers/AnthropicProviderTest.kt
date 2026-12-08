package com.opentalk.android.llm.providers

import com.opentalk.android.model.LlmError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AnthropicProviderTest {
    private val base = "https://api.anthropic.com/v1"

    @Test
    fun haikuKeepsTemperatureGolden() {
        val b = AnthropicProvider.build(call("claude-haiku-4-5", base, key = "sk-ant-test-12345"))
        assertEquals("https://api.anthropic.com/v1/messages", b.url)
        assertEquals(mapOf("x-api-key" to "sk-ant-test-12345", "anthropic-version" to "2023-06-01"), b.headers)
        assertBody(
            """{"model":"claude-haiku-4-5","max_tokens":300,"system":"SYS","messages":[{"role":"user","content":"USR"}],"temperature":0}""",
            b.body,
        )
    }

    @Test
    fun sonnet5OmitsTemperature() {
        val b = AnthropicProvider.build(call("claude-sonnet-5", base))
        assertBody(
            """{"model":"claude-sonnet-5","max_tokens":300,"system":"SYS","messages":[{"role":"user","content":"USR"}]}""",
            b.body,
        )
        assertFalse("temperature" in b.body)
    }

    @Test
    fun textBlocksAreConcatenated() {
        val v = json("""{"content":[{"type":"thinking","thinking":"hmm"},{"type":"text","text":"Hello"},{"type":"tool_use","name":"x"},{"type":"text","text":", world."}]}""")
        assertEquals("Hello, world.", AnthropicProvider.parse(v, "k"))
    }

    @Test
    fun errorTypeIsEmbeddedError() {
        val e = llmError { AnthropicProvider.parse(json("""{"type":"error","error":{"type":"overloaded_error","message":"Overloaded"}}"""), "k") }
        assertEquals(LlmError.Http(502, "Overloaded"), e)
        val coded = llmError { AnthropicProvider.parse(json("""{"type":"error","error":{"code":529,"message":"Overloaded"}}"""), "k") }
        assertEquals(LlmError.Http(529, "Overloaded"), coded)
        // an error type with no error object still fails
        assertTrue(llmError { AnthropicProvider.parse(json("""{"type":"error"}"""), "k") } is LlmError.Http)
    }

    @Test
    fun emptyContentNamesTheStopReason() {
        assertEquals(
            LlmError.InvalidOutput("empty completion (max_tokens)"),
            llmError { AnthropicProvider.parse(json("""{"content":[{"type":"thinking","thinking":"x"}],"stop_reason":"max_tokens"}"""), "k") },
        )
        assertEquals(
            LlmError.InvalidOutput("empty completion (no text in response)"),
            llmError { AnthropicProvider.parse(json("""{"content":[{"type":"text","text":"  "}]}"""), "k") },
        )
    }
}
