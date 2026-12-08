package com.opentalk.android.ui.home

import com.opentalk.android.model.OtConfig
import com.opentalk.android.model.RetryInfo
import com.opentalk.android.model.UiPhase
import com.opentalk.android.ui.UiHarness
import com.opentalk.android.ui.ViewModelTest
import com.opentalk.android.ui.onboarding.PermissionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import org.junit.Test

class HomeLogicTest : ViewModelTest() {
    private val mic = PermissionState(mic = true)

    @Test
    fun theBubbleNeedsMicAndAccessibilityOrOverlay() {
        assertEquals(BubbleToggle.NEEDS_SETUP, HomeLogic.toggle(true, PermissionState()))
        assertEquals(BubbleToggle.NEEDS_SETUP, HomeLogic.toggle(true, mic))
        assertEquals(BubbleToggle.NEEDS_SETUP, HomeLogic.toggle(true, PermissionState(accessibility = true, overlay = true)))
        assertEquals(BubbleToggle.ENABLED, HomeLogic.toggle(true, mic.copy(accessibility = true)))
        assertEquals(BubbleToggle.ENABLED, HomeLogic.toggle(true, mic.copy(overlay = true)))
    }

    @Test
    fun switchingOffAlwaysWorks() {
        assertEquals(BubbleToggle.DISABLED, HomeLogic.toggle(false, PermissionState()))
    }

    @Test
    fun aRevokedPermissionIsFlaggedOnlyWhileTheBubbleIsOn() {
        assertTrue(HomeLogic.permissionsLost(true, mic))
        assertFalse(HomeLogic.permissionsLost(false, mic))
        assertFalse(HomeLogic.permissionsLost(true, mic.copy(overlay = true)))
    }

    @Test
    fun phasesMapToTheStatusChip() {
        assertEquals(HomeStatus.READY, HomeLogic.status(UiPhase.IDLE))
        assertEquals(HomeStatus.RECORDING, HomeLogic.status(UiPhase.RECORDING))
        assertEquals(HomeStatus.TRANSCRIBING, HomeLogic.status(UiPhase.THINKING))
        assertEquals(HomeStatus.STARTING, HomeLogic.status(UiPhase.PREPARING))
    }

    @Test
    fun enablingWithoutPermissionsChangesNothing() {
        val h = UiHarness(permissions = mic)
        val vm = HomeViewModel(h.deps())
        assertEquals(BubbleToggle.NEEDS_SETUP, vm.setBubbleEnabled(true))
        assertFalse(h.configRepo.snapshot().bubble.enabled)
        assertEquals(0, h.bubble.starts)
    }

    @Test
    fun enablingWithPermissionsPersistsAndStartsTheService() {
        val h = UiHarness(permissions = mic.copy(overlay = true))
        val vm = HomeViewModel(h.deps())
        assertEquals(BubbleToggle.ENABLED, vm.setBubbleEnabled(true))
        assertTrue(h.restarted().bubble.enabled)
        assertEquals(1, h.bubble.starts)
        assertEquals(BubbleToggle.DISABLED, vm.setBubbleEnabled(false))
        assertFalse(h.restarted().bubble.enabled)
        assertEquals(1, h.bubble.stops)
    }

    @Test
    fun theBannerShowsWhenSpeechToTextIsNotConfigured() {
        val h = UiHarness()
        h.stt.preflightFailure = com.opentalk.android.model.SttException(com.opentalk.android.model.SttErrorCode.NOT_CONFIGURED, "no key")
        val vm = HomeViewModel(h.deps())
        assertTrue(vm.state.value.sttNotConfigured)
        h.stt.preflightFailure = null
        h.configRepo.let { kotlinx.coroutines.runBlocking { it.update { c: OtConfig -> c.copy(theme = "dark") } } }
        assertFalse(vm.state.value.sttNotConfigured)
    }

    @Test
    fun theRetryRowFollowsTheRetrySlot() {
        val h = UiHarness()
        val vm = HomeViewModel(h.deps())
        assertFalse(vm.state.value.retryAvailable)
        h.controller.retry.value = RetryInfo(3, false)
        assertTrue(vm.state.value.retryAvailable)
        vm.retryLast()
        assertEquals(1, h.controller.retried)
    }

    @Test
    fun copyingARecentRowWritesTheClipboardAndSaysSo() {
        val entry = com.opentalk.android.model.HistoryEntry(id = 5, ts = 1_700_000_000_000, text = "ship it", provider = "openai")
        val h = UiHarness()
        val vm = HomeViewModel(h.deps())
        val said = mutableListOf<com.opentalk.android.ui.UiMessage>()
        val job = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch { vm.messages.toList(said) }
        vm.copy(entry)
        assertTrue(h.clipboard.writes.any { it.first == "ship it" })
        assertEquals(listOf<com.opentalk.android.ui.UiMessage>(com.opentalk.android.ui.UiMessage.Text(com.opentalk.android.R.string.ui_hist_copied)), said)
        h.clipboard.succeed = false
        vm.copy(entry)
        assertEquals(com.opentalk.android.ui.UiMessage.Text(com.opentalk.android.R.string.ui_hist_copy_failed), said.last())
        job.cancel()
    }

    @Test
    fun withoutOverlayOrAccessibilityTheSwitchUsesTheAndroidBubble() {
        val sb = PermissionState(mic = true, systemBubbleSupported = true)
        assertEquals(BubbleToggle.SYSTEM_ENABLED, HomeLogic.toggle(true, sb) { true })
        assertEquals(BubbleToggle.NEEDS_BUBBLE_SETTINGS, HomeLogic.toggle(true, sb) { false })
        // the classic bubble wins when it can run; Android 10 has no app bubbles; no microphone -> setup
        assertEquals(BubbleToggle.ENABLED, HomeLogic.toggle(true, sb.copy(overlay = true)) { error("not asked") })
        assertEquals(BubbleToggle.NEEDS_SETUP, HomeLogic.toggle(true, sb.copy(systemBubbleSupported = false)) { true })
        assertEquals(BubbleToggle.NEEDS_SETUP, HomeLogic.toggle(true, sb.copy(mic = false)) { true })
    }
}
