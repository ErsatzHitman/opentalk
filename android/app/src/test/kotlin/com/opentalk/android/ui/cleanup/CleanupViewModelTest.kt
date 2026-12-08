package com.opentalk.android.ui.cleanup

import com.opentalk.android.model.OtConfig
import com.opentalk.android.ui.UiHarness
import com.opentalk.android.ui.ViewModelTest
import org.junit.Assert.assertEquals
import org.junit.Test

class CleanupViewModelTest : ViewModelTest() {
    @Test
    fun theDefaultPromptFollowsTheTranscriptionLanguage() {
        val h = UiHarness(OtConfig(language = "de"))
        val vm = CleanupViewModel(h.deps())
        assertEquals("CLEANUP SYSTEM PROMPT [de]", vm.state.value.defaultPrompt)
        h.configRepo.let { repo -> kotlinx.coroutines.runBlocking { repo.update { it.copy(language = "fr") } } }
        assertEquals("CLEANUP SYSTEM PROMPT [fr]", vm.state.value.defaultPrompt)
    }

    @Test
    fun anEditedPromptEqualToTheDefaultOfTheCurrentLanguageIsStoredAsEmpty() {
        val h = UiHarness(OtConfig(language = "de"))
        val vm = CleanupViewModel(h.deps())
        vm.setPrompt("CLEANUP SYSTEM PROMPT [de]")
        assertEquals("", h.configRepo.snapshot().aiCleanup.customPrompt)
        vm.setPrompt("my own")
        assertEquals("my own", h.configRepo.snapshot().aiCleanup.customPrompt)
    }

    @Test
    fun theModelFieldShowsTheStoredValueAndTheRegistryDefaultOnlyAsAHint() {
        val h = UiHarness(OtConfig().let { it.copy(aiCleanup = it.aiCleanup.copy(enabled = true)) })
        val vm = CleanupViewModel(h.deps())
        val s0 = vm.state.value
        assertEquals("nothing stored: the field is empty", "", s0.cleanupModel)
        assertEquals("", s0.rewriteModel)
        // clearing a stored model must not make the default come back into the field
        vm.setCleanupModel("my/model")
        assertEquals("my/model", vm.state.value.cleanupModel)
        vm.setCleanupModel("")
        assertEquals("", vm.state.value.cleanupModel)
        assertEquals("", h.configRepo.snapshot().aiCleanup.models[h.configRepo.snapshot().aiCleanup.provider].orEmpty())
        vm.setRewriteModel("other/model")
        assertEquals("other/model", vm.state.value.rewriteModel)
    }
}
