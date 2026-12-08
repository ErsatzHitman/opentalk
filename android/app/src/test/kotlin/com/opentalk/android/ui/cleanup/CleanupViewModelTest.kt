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
}
