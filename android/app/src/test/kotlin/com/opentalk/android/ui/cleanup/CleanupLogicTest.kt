package com.opentalk.android.ui.cleanup

import com.opentalk.android.model.AiCleanupConfig
import com.opentalk.android.model.LlmTask
import com.opentalk.android.model.OtConfig
import com.opentalk.android.testing.Fixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CleanupLogicTest {
    private val base = Fixtures.registries()
    private val reg = base.copy(
        llm = base.llm + com.opentalk.android.api.LlmProviderInfo(
            id = "custom", name = "Custom", baseUrl = "", secretName = "custom_llm", keyUrl = "", enterprise = false,
            models = emptyList(), defaultModel = "",
        ),
    )

    private fun cfg(ai: AiCleanupConfig) = OtConfig(aiCleanup = ai)

    @Test
    fun nothingIsWrongWhileBothAiFeaturesAreOff() {
        assertNull(CleanupLogic.problem(cfg(AiCleanupConfig(enabled = false, rewriteEnabled = false)), reg, { false }))
    }

    @Test
    fun aMissingKeyIsReportedForTheOpenAiProvider() {
        val c = cfg(AiCleanupConfig(enabled = true, rewriteEnabled = false, provider = "openai", models = mapOf("openai" to "gpt-5-nano")))
        assertEquals(AiProblem.NO_KEY, CleanupLogic.problem(c, reg, { false }))
        assertNull(CleanupLogic.problem(c, reg, { it == "openai" }))
    }

    @Test
    fun anUnknownOrDeferredProviderIsNotSetUp() {
        assertEquals(AiProblem.NOT_SET_UP, CleanupLogic.problem(cfg(AiCleanupConfig(enabled = true, provider = "nope")), reg, { true }))
    }

    @Test
    fun theCustomProviderNeedsABaseUrlAndAModelButNoKey() {
        val none = cfg(AiCleanupConfig(enabled = true, provider = "custom", customBaseUrl = "", models = mapOf("custom" to "llama")))
        assertEquals(AiProblem.NOT_SET_UP, CleanupLogic.problem(none, reg, { false }))
        val noModel = cfg(AiCleanupConfig(enabled = true, rewriteEnabled = false, provider = "custom", customBaseUrl = "http://lan/v1"))
        assertEquals("the registry has no default model for custom", AiProblem.NOT_SET_UP, CleanupLogic.problem(noModel, reg, { false }))
        assertEquals(AiProblem.NOT_SET_UP, CleanupLogic.problem(noModel, reg, { false }, forSample = true))
        val ok = cfg(AiCleanupConfig(enabled = true, rewriteEnabled = false, provider = "custom", customBaseUrl = "http://lan/v1", models = mapOf("custom" to "llama")))
        assertNull(CleanupLogic.problem(ok, reg, { false }))
        val rewriteNoModel = cfg(AiCleanupConfig(enabled = false, rewriteEnabled = true, provider = "custom", customBaseUrl = "http://lan/v1", models = mapOf("custom" to "llama")))
        assertEquals("the rewrite needs its own model", AiProblem.NOT_SET_UP, CleanupLogic.problem(rewriteNoModel, reg, { false }))
    }

    @Test
    fun theSampleChecksTheModelOfTheFeatureInUse() {
        val c = cfg(AiCleanupConfig(enabled = false, rewriteEnabled = true, provider = "openai", models = mapOf("openai" to "gpt-5-nano")))
        assertEquals(LlmTask.REWRITE, CleanupLogic.sampleTask(c))
        assertEquals(AiProblem.NO_KEY, CleanupLogic.problem(c, reg, { false }, forSample = true))
        val both = cfg(AiCleanupConfig(enabled = true, rewriteEnabled = true, provider = "openai"))
        assertEquals(LlmTask.CLEANUP, CleanupLogic.sampleTask(both))
    }

    @Test
    fun theSampleConfigUsesTheRewriteModelAndDeploymentWhenOnlyTheRewriteIsOnAndSkipsTheDeterministicStages() {
        val rewriteOnly = cfg(
            AiCleanupConfig(
                enabled = false, rewriteEnabled = true, provider = "openai",
                models = mapOf("openai" to "cleanup-model"), rewriteModels = mapOf("openai" to "rewrite-model"),
                azureDeployment = "cl", rewriteAzureDeployment = "rw",
            ),
        )
        val s = CleanupLogic.sampleConfig(rewriteOnly)
        assertTrue(s.aiCleanup.enabled)
        assertFalse(s.aiCleanup.rewriteEnabled)
        assertEquals("rewrite-model", s.aiCleanup.models["openai"])
        assertEquals("rw", s.aiCleanup.azureDeployment)
        assertEquals("off", s.fillerMode)
        val cleanup = CleanupLogic.sampleConfig(cfg(AiCleanupConfig(enabled = true, provider = "openai", models = mapOf("openai" to "cleanup-model"), rewriteModels = mapOf("openai" to "rewrite-model"))))
        assertEquals("cleanup-model", cleanup.aiCleanup.models["openai"])
    }

    @Test
    fun thePromptEditorShowsTheDefaultWhenNothingIsStoredAndStoresNothingWhenUnchanged() {
        assertEquals("DEFAULT", CleanupLogic.editorText("", "DEFAULT"))
        assertEquals("mine", CleanupLogic.editorText("mine", "DEFAULT"))
        assertEquals("", CleanupLogic.storedPrompt("DEFAULT", "DEFAULT"))
        assertEquals("", CleanupLogic.storedPrompt("  ", "DEFAULT"))
        assertEquals("mine", CleanupLogic.storedPrompt("mine", "DEFAULT"))
    }

    @Test
    fun bedrockAndVertexAreHiddenFromTheProviderList() {
        val ids = CleanupLogic.providers(reg).map { it.id }
        assertFalse("bedrock" in ids)
        assertFalse("vertex" in ids)
        assertTrue("openai" in ids)
    }
}
