package com.opentalk.android.ui.stt

import com.opentalk.android.api.OnDeviceMode
import com.opentalk.android.model.OtConfig
import com.opentalk.android.model.SttConfig
import com.opentalk.android.model.SttErrorCode
import com.opentalk.android.model.SttException
import com.opentalk.android.testing.Fixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SttPickerTest {
    private val reg = Fixtures.registries()

    @Test
    fun onlyProvidersWithABatchModelAreOffered_assemblyAiIsHidden() {
        val ids = SttPicker.providers(reg).map { it.id }
        assertEquals(listOf("openai", "gemini", "groq", "custom"), ids)
        assertFalse("assemblyai" in ids)
    }

    @Test
    fun streamingOnlyModelsAreNeverListed() {
        val gemini = SttPicker.info(reg, "gemini")!!
        assertEquals(listOf("gemini-3.5-transcribe"), SttPicker.models(gemini).map { it.id })
    }

    @Test
    fun theCustomEndpointIsAlwaysOfferedEvenWithoutModels() {
        assertTrue(SttPicker.isOffered(SttPicker.info(reg, "custom")!!))
    }

    @Test
    fun testHintFollowsTheEngineAndTheKey() {
        val openai = SttPicker.info(reg, "openai")
        val cloud = OtConfig()
        assertEquals(TestHint.SAVE_KEY, SttPicker.testHint(cloud, openai) { false })
        assertEquals(TestHint.READY, SttPicker.testHint(cloud, openai) { it == "openai" })
        val local = cloud.copy(stt = cloud.stt.copy(engine = "local"))
        assertEquals(TestHint.SWITCH_TO_CLOUD, SttPicker.testHint(local, openai) { true })
        val custom = cloud.copy(stt = cloud.stt.copy(provider = "custom", customBaseUrl = ""))
        assertEquals(TestHint.ENTER_BASE_URL, SttPicker.testHint(custom, SttPicker.info(reg, "custom")) { true })
    }

    @Test
    fun isConfiguredUsesThePreflightForCloudAndTheRecognizerForLocal() {
        val cloud = OtConfig()
        val local = OtConfig(stt = SttConfig(engine = "local"))
        val notReady = SttException(SttErrorCode.NOT_CONFIGURED, "no key")
        assertTrue(SttPicker.isConfigured(cloud, null, OnDeviceMode.UNAVAILABLE))
        assertFalse(SttPicker.isConfigured(cloud, notReady, OnDeviceMode.FED))
        assertFalse(SttPicker.isConfigured(local, null, OnDeviceMode.UNAVAILABLE))
        assertTrue(SttPicker.isConfigured(local, notReady, OnDeviceMode.LIVE))
    }

    @Test
    fun cortiNeedsAClientIdAndSecretAndCustomKeyIsOptional() {
        val corti = com.opentalk.android.api.SttProviderInfo("corti", "Corti", "corti", "https://corti.example", emptyList(), "")
        assertEquals(2, SttPicker.keyFields(corti).size)
        val custom = SttPicker.info(reg, "custom")!!
        assertFalse(SttPicker.keyFields(custom).single().required)
        assertNull(SttPicker.keyFields(custom).single().keyUrl)
    }
}
