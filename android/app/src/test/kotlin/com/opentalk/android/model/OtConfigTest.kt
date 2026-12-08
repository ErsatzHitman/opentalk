package com.opentalk.android.model

import com.opentalk.android.api.Registries
import com.opentalk.android.testing.Fixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OtConfigTest {
    private val reg = Fixtures.registries()

    private fun cfg(provider: String, models: Map<String, String> = emptyMap()) = OtConfig(stt = SttConfig(provider = provider, models = models))

    @Test
    fun sttModelUsesTheConfiguredModel() {
        assertEquals("whisper-1", cfg("openai", mapOf("openai" to "whisper-1")).sttModel(reg))
    }

    @Test
    fun sttModelFallsBackToTheProviderDefault() {
        assertEquals("gpt-4o-mini-transcribe", cfg("openai").sttModel(reg))
        assertEquals("gpt-4o-mini-transcribe", cfg("openai", mapOf("openai" to "")).sttModel(reg))
    }

    @Test
    fun sttModelNeverReturnsAStreamingOnlyModel() {
        assertEquals("gemini-3.5-transcribe", cfg("gemini", mapOf("gemini" to "gemini-3.5-transcribe-live")).sttModel(reg))
        assertEquals("gemini-3.5-transcribe", cfg("gemini").sttModel(reg))
    }

    @Test
    fun sttModelOfAProviderWithoutBatchModelIsItsDefault() {
        // Reported by SttService.preflight as NOT_CONFIGURED.
        assertEquals("universal-streaming-english", cfg("assemblyai").sttModel(reg))
    }

    @Test
    fun sttModelOfCustomIsTheCustomModelOrWhisper() {
        assertEquals("my-model", OtConfig(stt = SttConfig(provider = "custom", customModel = "my-model")).sttModel(reg))
        assertEquals("whisper-1", OtConfig(stt = SttConfig(provider = "custom", customModel = "  ")).sttModel(reg))
    }

    @Test
    fun sttModelOfAnUnknownProviderIsTheConfiguredValueOrEmpty() {
        assertEquals("", cfg("martian").sttModel(reg))
        assertEquals("x", cfg("martian", mapOf("martian" to "x")).sttModel(reg))
    }

    @Test
    fun llmModelPerTask() {
        val cfg = OtConfig(
            aiCleanup = AiCleanupConfig(
                provider = "anthropic", models = mapOf("anthropic" to "cleanup-model"), rewriteModels = mapOf("anthropic" to " rewrite-model "),
            ),
        )
        assertEquals("cleanup-model", cfg.llmModel(LlmTask.CLEANUP, reg))
        assertEquals("rewrite-model", cfg.llmModel(LlmTask.REWRITE, reg))
        assertEquals("rewrite-model", cfg.llmModel(LlmTask.GUIDED_REWRITE, reg))
    }

    @Test
    fun llmModelFallsBackToTheRegistryDefaultAndNeverSharesTheCleanupModel() {
        val cfg = OtConfig(aiCleanup = AiCleanupConfig(provider = "openai", models = mapOf("openai" to "gpt-5-mini")))
        assertEquals("gpt-5-mini", cfg.llmModel(LlmTask.CLEANUP, reg))
        assertEquals("gpt-5-nano", cfg.llmModel(LlmTask.REWRITE, reg))
        assertEquals("", OtConfig(aiCleanup = AiCleanupConfig(provider = "martian")).llmModel(LlmTask.CLEANUP, reg))
    }

    @Test
    fun rewriteTriggerEffective() {
        assertEquals("rewrite this concisely", OtConfig().rewriteTriggerEffective())
        assertEquals("make it shorter", OtConfig(rewriteTrigger = "  make it shorter ").rewriteTriggerEffective())
        assertNull(OtConfig(rewriteTrigger = "   ").rewriteTriggerEffective())
        assertNull(OtConfig(aiCleanup = AiCleanupConfig(rewriteEnabled = false)).rewriteTriggerEffective())
    }

    @Test
    fun normalizedCoercesEnumLikeStrings() {
        val bad = OtConfig(
            theme = "sepia", fillerMode = "loud", activationMode = "shout",
            stt = SttConfig(engine = "quantum", provider = "martian"),
            aiCleanup = AiCleanupConfig(provider = "skynet"),
        ).normalized(reg)
        assertEquals("auto", bad.theme)
        assertEquals("standard", bad.fillerMode)
        assertEquals("tap", bad.activationMode)
        assertEquals("cloud", bad.stt.engine)
        assertEquals("openai", bad.stt.provider)
        assertEquals("openrouter", bad.aiCleanup.provider)
    }

    @Test
    fun normalizedKeepsValidValues() {
        val cfg = Fixtures.fullyPopulatedConfig()
        assertEquals(cfg, cfg.normalized(Registries(emptyList(), emptyList())))
    }

    @Test
    fun normalizedDropsModelKeysThatAreNotProviderIds() {
        val cfg = OtConfig(
            stt = SttConfig(models = mapOf("openai" to "a", "bogus" to "b")),
            aiCleanup = AiCleanupConfig(models = mapOf("anthropic" to "c", "bogus" to "d"), rewriteModels = mapOf("bogus" to "e", "openai" to "f")),
        ).normalized(reg)
        assertEquals(setOf("openai"), cfg.stt.models.keys)
        assertEquals(setOf("anthropic"), cfg.aiCleanup.models.keys)
        assertEquals(setOf("openai"), cfg.aiCleanup.rewriteModels.keys)
    }

    @Test
    fun normalizedClampsNegativeNumbers() {
        val cfg = OtConfig(
            version = -1, historyRetentionDays = -5,
            stt = SttConfig(timeoutMs = -1),
            aiCleanup = AiCleanupConfig(timeoutMs = -2, rewriteTimeoutMs = -3),
        ).normalized(reg)
        assertEquals(0, cfg.version)
        assertEquals(0, cfg.historyRetentionDays)
        assertEquals(0L, cfg.stt.timeoutMs)
        assertEquals(0L, cfg.aiCleanup.timeoutMs)
        assertEquals(0L, cfg.aiCleanup.rewriteTimeoutMs)
    }

    @Test
    fun toCoreJsonDropsAndroidOnlyKeysEvenWhenSet() {
        val text = OtConfig(micDeviceAndroid = 3, micDeviceKey = "3|x|y", bubble = BubblePrefs(enabled = true)).toCoreJson()
        assertTrue(text, "\"bubble\"" !in text && "mic_device_android" !in text && "mic_device_android_key" !in text)
        assertTrue(text, "\"theme\":\"auto\"" in text)
    }
}
