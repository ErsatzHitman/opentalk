package com.opentalk.android.ui.stt

import com.opentalk.android.model.OtConfig
import com.opentalk.android.ui.UiHarness
import com.opentalk.android.ui.ViewModelTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SttViewModelTest : ViewModelTest() {
    private fun harness() = UiHarness()

    @Test
    fun theStateOffersOnlyBatchProviders() {
        val vm = SttViewModel(harness().deps())
        assertEquals(listOf("openai", "gemini", "groq", "custom"), vm.state.value.providers.map { it.id })
    }

    @Test
    fun aHandEditedAssemblyAiConfigIsFlaggedHiddenWithNoModelsOrKeys() {
        val h = UiHarness(OtConfig().let { it.copy(stt = it.stt.copy(provider = "assemblyai")) })
        val s = SttViewModel(h.deps()).state.value
        assertTrue(s.providerHidden)
        assertTrue(s.models.isEmpty())
        assertTrue(s.keyFields.isEmpty())
    }

    @Test
    fun everySettingWritesThroughTheRepositoryAndSurvivesARestart() {
        val h = harness()
        val vm = SttViewModel(h.deps())
        vm.setEngine("local")
        vm.setProvider("groq")
        vm.setModel("whisper-large-v3-turbo")
        vm.setCustomBaseUrl("  http://lan:8080/v1 ")
        vm.setCustomModel(" my-whisper ")
        vm.setCortiEnvironment("eu")
        vm.setCortiTenant(" acme ")
        vm.setLanguage("de")
        val back = h.restarted()
        assertEquals("local", back.stt.engine)
        assertEquals("groq", back.stt.provider)
        assertEquals("whisper-large-v3-turbo", back.stt.models["groq"])
        assertEquals("http://lan:8080/v1", back.stt.customBaseUrl)
        assertEquals("my-whisper", back.stt.customModel)
        assertEquals("eu", back.stt.cortiEnvironment)
        assertEquals("acme", back.stt.cortiTenant)
        assertEquals("de", back.language)
        assertEquals(8, h.configRepo.updates)
    }

    @Test
    fun theCortiEnvironmentOnlyEverHoldsUsOrEu() {
        val h = harness()
        val vm = SttViewModel(h.deps())
        vm.setCortiEnvironment("EU ")
        assertEquals("eu", h.configRepo.snapshot().stt.cortiEnvironment)
        vm.setCortiEnvironment("mars")
        vm.setCortiEnvironment("")
        assertEquals("invalid values are never saved", "eu", h.configRepo.snapshot().stt.cortiEnvironment)
        vm.setCortiEnvironment("us")
        assertEquals("us", h.configRepo.snapshot().stt.cortiEnvironment)
    }

    @Test
    fun theLiveRecognizerIsFlaggedAsPossiblyUsingTheNetwork() {
        val h = harness()
        for ((mode, expected) in listOf(
            com.opentalk.android.api.OnDeviceMode.LIVE to true,
            com.opentalk.android.api.OnDeviceMode.FED to false,
            com.opentalk.android.api.OnDeviceMode.UNAVAILABLE to false,
        )) {
            h.onDevice.mode = mode
            assertEquals(mode.name, expected, SttViewModel(h.deps()).state.value.onDeviceMayUseNetwork)
        }
    }

    @Test
    fun savingAKeyGoesToTheSecretStoreAndTheStateOnlyCarriesTheMaskedForm() {
        val h = harness()
        val vm = SttViewModel(h.deps())
        vm.saveKey("openai", "sk-abcdefghijkl1234")
        assertEquals("sk-abcdefghijkl1234", h.secrets.get("openai"))
        val field = vm.state.value.keyFields.single()
        assertTrue(field.stored)
        assertEquals("sk-...1234", field.masked)
        assertFalse("the raw key must not be in the config", h.restarted().toString().contains("abcdefghijkl"))
        vm.removeKey("openai")
        assertFalse(h.secrets.has("openai"))
        assertNull(vm.state.value.keyFields.single().masked)
    }

    @Test
    fun theTestButtonIsRefusedUntilTheKeyIsSaved() {
        val h = harness()
        val vm = SttViewModel(h.deps())
        assertEquals(TestHint.SAVE_KEY, vm.state.value.testHint)
        vm.runTest()
        assertTrue(vm.state.value.test is TestState.Idle)
        vm.saveKey("openai", "sk-abcdefghijkl1234")
        assertEquals(TestHint.READY, vm.state.value.testHint)
        vm.runTest()
        assertTrue(vm.state.value.test is TestState.Done)
    }

    @Test
    fun aTestResultIsDroppedWhenTheProviderOrAKeyChangesAfterItStarted() {
        val h = harness()
        h.secrets.set("groq", "gsk_abc123456789")
        h.configRepo.let { r -> kotlinx.coroutines.runBlocking { r.update { it.copy(stt = it.stt.copy(provider = "groq")) } } }
        val vm = SttViewModel(h.deps())
        vm.runTest()
        assertTrue("the test finished for this config", vm.state.value.test is TestState.Done)
        vm.setProvider("openai")
        assertEquals("another provider never shows the old outcome", TestState.Idle, vm.state.value.test)

        vm.setProvider("groq")
        vm.runTest()
        assertTrue(vm.state.value.test is TestState.Done)
        vm.saveKey("groq", "gsk_other123456789")
        assertEquals("a changed key drops it too", TestState.Idle, vm.state.value.test)
    }

    @Test
    fun theBuiltStateIsNotTheLoadingPlaceholder() {
        val vm = SttViewModel(harness().deps())
        assertFalse(vm.state.value.loading)
    }
}
