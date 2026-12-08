package com.opentalk.android.llm.providers

import com.opentalk.android.model.LlmError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class GeminiGenerateProviderTest {
    private val base = "https://generativelanguage.googleapis.com/v1beta"

    @Test
    fun flashLiteUsesMinimalThinkingLevelAndTemperatureOne() {
        val b = GeminiGenerateProvider.build(call("gemini-3.5-flash-lite", base, key = "AIza-test-key-123"))
        assertEquals("https://generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash-lite:generateContent", b.url)
        assertEquals(mapOf("x-goog-api-key" to "AIza-test-key-123"), b.headers)
        assertBody(
            """{"contents":[{"role":"user","parts":[{"text":"USR"}]}],
               "generationConfig":{"temperature":1,"maxOutputTokens":1324,"thinkingConfig":{"thinkingLevel":"minimal"}},
               "systemInstruction":{"parts":[{"text":"SYS"}]}}""",
            b.body,
        )
    }

    @Test
    fun gemini3ProUsesLowThinking() {
        val b = GeminiGenerateProvider.build(call("gemini-3.1-pro", base))
        assertEquals("""{"thinkingLevel":"low"}""", b.body["generationConfig"]!!.let { (it as kotlinx.serialization.json.JsonObject)["thinkingConfig"].toString() })
    }

    @Test
    fun gemini25ThinkingBudgets() {
        val flash = GeminiGenerateProvider.build(call("gemini-2.5-flash", base))
        assertBody(
            """{"contents":[{"role":"user","parts":[{"text":"USR"}]}],
               "generationConfig":{"temperature":0,"maxOutputTokens":1324,"thinkingConfig":{"thinkingBudget":0}},
               "systemInstruction":{"parts":[{"text":"SYS"}]}}""",
            flash.body,
        )
        val pro = GeminiGenerateProvider.build(call("gemini-2.5-pro", base))
        assertEquals("""{"thinkingBudget":128}""", (pro.body["generationConfig"] as kotlinx.serialization.json.JsonObject)["thinkingConfig"].toString())
    }

    @Test
    fun gemmaInlinesTheSystemPromptAndHasNoThinkingConfig() {
        val b = GeminiGenerateProvider.build(call("gemma-4-31b-it", base))
        assertBody(
            """{"contents":[{"role":"user","parts":[{"text":"SYS\n\nUSR"}]}],"generationConfig":{"temperature":0,"maxOutputTokens":1324}}""",
            b.body,
        )
        assertFalse("systemInstruction" in b.body)
    }

    @Test
    fun modelsPrefixIsStrippedFromTheUrl() {
        val b = GeminiGenerateProvider.build(call("models/gemini-3.5-flash", base))
        assertEquals("$base/models/gemini-3.5-flash:generateContent", b.url)
        assertEquals(1, ((b.body["generationConfig"] as kotlinx.serialization.json.JsonObject)["temperature"] as kotlinx.serialization.json.JsonPrimitive).content.toInt())
    }

    @Test
    fun partsAreJoinedSkippingThoughts() {
        val v = json("""{"candidates":[{"content":{"parts":[{"text":"thinking...","thought":true},{"text":"Hello"},{"text":", world."}]}}]}""")
        assertEquals("Hello, world.", GeminiGenerateProvider.parse(v, "k"))
    }

    @Test
    fun blockReasonIsInvalidOutput() {
        assertEquals(
            LlmError.InvalidOutput("prompt blocked (SAFETY)"),
            llmError { GeminiGenerateProvider.parse(json("""{"promptFeedback":{"blockReason":"SAFETY"}}"""), "k") },
        )
    }

    @Test
    fun emptyAndEmbeddedErrors() {
        assertEquals(
            LlmError.InvalidOutput("empty completion (MAX_TOKENS)"),
            llmError { GeminiGenerateProvider.parse(json("""{"candidates":[{"content":{"parts":[{"text":"x","thought":true}]},"finishReason":"MAX_TOKENS"}]}"""), "k") },
        )
        assertEquals(
            LlmError.InvalidOutput("empty completion (no text in response)"),
            llmError { GeminiGenerateProvider.parse(json("{}"), "k") },
        )
        assertEquals(
            LlmError.Http(400, "API key not valid"),
            llmError { GeminiGenerateProvider.parse(json("""{"error":{"code":400,"message":"API key not valid","status":"INVALID_ARGUMENT"}}"""), "k") },
        )
    }
}
