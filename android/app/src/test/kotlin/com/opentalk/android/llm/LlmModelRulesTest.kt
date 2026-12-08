package com.opentalk.android.llm

import com.opentalk.android.model.AiCleanupConfig
import com.opentalk.android.model.LlmProviderId
import com.opentalk.android.model.LlmTask
import com.opentalk.android.model.OtConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LlmModelRulesTest {
    @Test
    fun openaiTemperatureRule() {
        for (m in listOf("gpt-5-nano", "gpt-5", "gpt-5-mini", "gpt-5.5", "gpt-6-astra", "o1", "o3", "o3-mini", "o4-mini", "openai/gpt-5-mini", "OpenAI/O3")) {
            assertTrue(m, LlmModelRules.openaiRejectsTemperature(m))
        }
        for (m in listOf("gpt-4.1-mini", "gpt-4.1-nano", "gpt-4o", "gpt-4", "omni-prod", "o", "oss", "custom-model", "")) {
            assertFalse(m, LlmModelRules.openaiRejectsTemperature(m))
        }
    }

    @Test
    fun openaiReasoningEffortRule() {
        assertEquals("minimal", LlmModelRules.openaiReasoningEffort("gpt-5-nano"))
        assertEquals("minimal", LlmModelRules.openaiReasoningEffort("gpt-5"))
        assertEquals("minimal", LlmModelRules.openaiReasoningEffort("openai/gpt-5-mini"))
        assertEquals("low", LlmModelRules.openaiReasoningEffort("gpt-5.5"))
        assertEquals("low", LlmModelRules.openaiReasoningEffort("gpt-6-astra"))
        assertNull(LlmModelRules.openaiReasoningEffort("gpt-4.1-mini"))
        assertNull(LlmModelRules.openaiReasoningEffort("o3"))
        assertNull(LlmModelRules.openaiReasoningEffort("o4-mini"))
    }

    @Test
    fun anthropicTemperatureRule() {
        // haiku 4.5 keeps temperature, sonnet 5 omits it (acceptance edges)
        assertFalse(LlmModelRules.anthropicRejectsTemperature("claude-haiku-4-5"))
        assertTrue(LlmModelRules.anthropicRejectsTemperature("claude-sonnet-5"))
        assertFalse(LlmModelRules.anthropicRejectsTemperature("claude-sonnet-4-5"))
        assertFalse(LlmModelRules.anthropicRejectsTemperature("claude-opus-4-1-20250805"))
        assertFalse(LlmModelRules.anthropicRejectsTemperature("claude-opus-4-6"))
        assertTrue(LlmModelRules.anthropicRejectsTemperature("claude-opus-4-7"))
        assertTrue(LlmModelRules.anthropicRejectsTemperature("claude-opus-4.8"))
        assertTrue(LlmModelRules.anthropicRejectsTemperature("claude-opus-5"))
        assertTrue(LlmModelRules.anthropicRejectsTemperature("claude-haiku-6"))
        assertFalse(LlmModelRules.anthropicRejectsTemperature("claude-haiku-5"))
        assertTrue(LlmModelRules.anthropicRejectsTemperature("claude-fable-1"))
        assertTrue(LlmModelRules.anthropicRejectsTemperature("anthropic/claude-mythos"))
        // a date stamp is not a version
        assertFalse(LlmModelRules.anthropicRejectsTemperature("claude-3-5-sonnet-20241022"))
        assertFalse(LlmModelRules.anthropicRejectsTemperature("claude-4-opus"))
        assertFalse(LlmModelRules.anthropicRejectsTemperature("something-else"))
    }

    @Test
    fun geminiRules() {
        assertEquals(1, LlmModelRules.geminiTemperature("gemini-3.5-flash-lite"))
        assertEquals(1, LlmModelRules.geminiTemperature("gemini-3-pro"))
        assertEquals(0, LlmModelRules.geminiTemperature("gemini-2.5-flash"))
        assertEquals(0, LlmModelRules.geminiTemperature("gemma-3-27b-it"))
        assertEquals(1, LlmModelRules.geminiTemperature("models/gemini-3.5-flash"))

        fun cfg(m: String) = LlmModelRules.geminiThinkingConfig(m)?.toString()
        assertEquals("""{"thinkingBudget":0}""", cfg("gemini-2.5-flash"))
        assertEquals("""{"thinkingBudget":0}""", cfg("gemini-2.5-flash-lite"))
        assertEquals("""{"thinkingBudget":128}""", cfg("gemini-2.5-pro"))
        assertEquals("""{"thinkingLevel":"minimal"}""", cfg("gemini-3.5-flash-lite"))
        assertEquals("""{"thinkingLevel":"minimal"}""", cfg("models/gemini-3.5-flash"))
        assertEquals("""{"thinkingLevel":"low"}""", cfg("gemini-3.1-pro"))
        assertNull(cfg("gemma-4-31b-it"))
        assertNull(cfg("gemini-2.0-flash"))

        assertTrue(LlmModelRules.geminiSupportsSystemInstruction("gemini-3.5-flash-lite"))
        assertFalse(LlmModelRules.geminiSupportsSystemInstruction("gemma-4-31b-it"))
    }

    @Test
    fun azureRules() {
        assertTrue(LlmModelRules.azureIsReasoning("gpt-5-mini"))
        assertTrue(LlmModelRules.azureIsReasoning("o3-mini"))
        assertTrue(LlmModelRules.azureIsReasoning("O4"))
        assertFalse(LlmModelRules.azureIsReasoning("gpt-4.1-mini"))
        assertFalse(LlmModelRules.azureIsReasoning("cleanup"))
        assertFalse(LlmModelRules.azureIsReasoning("omni-prod"))
        assertTrue(LlmModelRules.azureSupportsReasoningEffort("2025-04-01-preview"))
        assertTrue(LlmModelRules.azureSupportsReasoningEffort("2025-04-01"))
        assertTrue(LlmModelRules.azureSupportsReasoningEffort("2026-01-15"))
        assertFalse(LlmModelRules.azureSupportsReasoningEffort("2024-10-21"))
        assertFalse(LlmModelRules.azureSupportsReasoningEffort("2025-03-01-preview"))
        assertTrue(LlmModelRules.azureSupportsReasoningEffort("v1"))
        assertTrue(LlmModelRules.azureSupportsReasoningEffort("preview"))
    }

    @Test
    fun outputBudget() {
        val p = LlmProviderId.GROQ
        assertEquals(256, LlmModelRules.maxTokens(10, p, "m", false))
        assertEquals(256, LlmModelRules.maxTokens(0, p, "m", false))
        assertEquals(600, LlmModelRules.maxTokens(300, p, "m", false))
        assertEquals(16_384, LlmModelRules.maxTokens(1_000_000, p, "m", false))
        // guided: the input counts double
        assertEquals(1200, LlmModelRules.maxTokens(300, p, "m", true))
        // OpenAI reasoning models get the 4096 floor, other OpenAI models and other providers do not
        assertEquals(4096, LlmModelRules.maxTokens(10, LlmProviderId.OPENAI, "gpt-5-nano", false))
        assertEquals(256, LlmModelRules.maxTokens(10, LlmProviderId.OPENAI, "gpt-4.1-mini", false))
        assertEquals(256, LlmModelRules.maxTokens(10, LlmProviderId.ANTHROPIC, "gpt-5-nano", false))
        assertEquals(8000, LlmModelRules.maxTokens(2000, LlmProviderId.OPENAI, "gpt-5-nano", true))
    }

    @Test
    fun timeoutDerivation() {
        fun cfg(cleanup: Long, rewrite: Long) = OtConfig(aiCleanup = AiCleanupConfig(timeoutMs = cleanup, rewriteTimeoutMs = rewrite))
        assertEquals(4_000L, LlmModelRules.timeoutMs(LlmTask.CLEANUP, cfg(0, 0)))
        assertEquals(6_000L, LlmModelRules.timeoutMs(LlmTask.CLEANUP, cfg(6_000, 0)))
        // the cleanup timeout is not clamped (desktop), a negative one means the default
        assertEquals(120_000L, LlmModelRules.timeoutMs(LlmTask.CLEANUP, cfg(120_000, 0)))
        assertEquals(4_000L, LlmModelRules.timeoutMs(LlmTask.CLEANUP, cfg(-5, 0)))
        for (t in listOf(LlmTask.REWRITE, LlmTask.GUIDED_REWRITE)) {
            assertEquals(30_000L, LlmModelRules.timeoutMs(t, cfg(1, 0)))
            assertEquals(30_000L, LlmModelRules.timeoutMs(t, cfg(1, -1)))
            assertEquals(250L, LlmModelRules.timeoutMs(t, cfg(1, 10)))
            assertEquals(1_500L, LlmModelRules.timeoutMs(t, cfg(1, 1_500)))
            assertEquals(60_000L, LlmModelRules.timeoutMs(t, cfg(1, 600_000)))
        }
    }
}
