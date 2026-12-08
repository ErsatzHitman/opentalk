package com.opentalk.android.llm.providers

import com.opentalk.android.model.LlmError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenAiResponsesProviderTest {
    private val base = "https://api.openai.com/v1"

    @Test
    fun gpt5NanoGolden() {
        val b = OpenAiResponsesProvider.build(call("gpt-5-nano", base))
        assertEquals("https://api.openai.com/v1/responses", b.url)
        assertEquals(mapOf("Authorization" to "Bearer sk-test-key-12345"), b.headers)
        assertBody(
            """{"model":"gpt-5-nano","input":[{"role":"system","content":"SYS"},{"role":"user","content":"USR"}],
               "max_output_tokens":300,"store":false,"reasoning":{"effort":"minimal"}}""",
            b.body,
        )
        assertFalse("gpt-5 rejects temperature", "temperature" in b.body)
    }

    @Test
    fun gpt41MiniKeepsTemperatureAndHasNoReasoning() {
        val b = OpenAiResponsesProvider.build(call("gpt-4.1-mini", base))
        assertBody(
            """{"model":"gpt-4.1-mini","input":[{"role":"system","content":"SYS"},{"role":"user","content":"USR"}],
               "max_output_tokens":300,"store":false,"temperature":0}""",
            b.body,
        )
    }

    @Test
    fun o3OmitsTemperatureAndEffort() {
        val b = OpenAiResponsesProvider.build(call("o3", base))
        assertBody(
            """{"model":"o3","input":[{"role":"system","content":"SYS"},{"role":"user","content":"USR"}],
               "max_output_tokens":300,"store":false}""",
            b.body,
        )
    }

    @Test
    fun laterGptFamiliesUseLowEffort() {
        val b = OpenAiResponsesProvider.build(call("gpt-5.5", base))
        assertEquals("low", b.body["reasoning"]!!.toString().substringAfter("effort\":\"").substringBefore("\""))
        assertFalse("temperature" in b.body)
    }

    @Test
    fun outputTextWins() {
        assertEquals("Hello.", OpenAiResponsesProvider.parse(json("""{"output_text":"Hello.","output":[{"type":"message","content":[{"text":"other"}]}]}"""), "k"))
    }

    @Test
    fun outputItemsAreConcatenatedSkippingReasoning() {
        val v = json(
            """{"output":[{"type":"reasoning","summary":[{"text":"thinking"}],"content":[{"text":"hidden"}]},
               {"type":"message","content":[{"type":"output_text","text":"Hello"},{"type":"output_text","text":", world."}]},
               {"content":[{"text":" Tail."}]}]}""",
        )
        assertEquals("Hello, world. Tail.", OpenAiResponsesProvider.parse(v, "k"))
    }

    @Test
    fun blankOutputTextFallsBackToItems() {
        assertEquals("ok", OpenAiResponsesProvider.parse(json("""{"output_text":"  ","output":[{"type":"message","content":[{"text":"ok"}]}]}"""), "k"))
    }

    @Test
    fun emptyCompletionNamesTheReason() {
        val e = llmError { OpenAiResponsesProvider.parse(json("""{"output":[],"incomplete_details":{"reason":"max_output_tokens"}}"""), "k") }
        assertEquals(LlmError.InvalidOutput("empty completion (max_output_tokens)"), e)
        val e2 = llmError { OpenAiResponsesProvider.parse(json("{}"), "k") }
        assertEquals(LlmError.InvalidOutput("empty completion (no text in response)"), e2)
    }

    @Test
    fun embeddedErrorIsHttp() {
        val e = llmError { OpenAiResponsesProvider.parse(json("""{"error":{"code":429,"message":"rate limited for sk-test-key-12345"}}"""), "sk-test-key-12345") }
        assertEquals(LlmError.Http(429, "rate limited for [redacted]"), e)
        assertTrue(llmError { OpenAiResponsesProvider.parse(json("""{"error":{"message":"m"}}"""), "k") } is LlmError.Http)
    }
}
