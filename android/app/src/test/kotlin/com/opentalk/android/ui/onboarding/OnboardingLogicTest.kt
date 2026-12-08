package com.opentalk.android.ui.onboarding

import com.opentalk.android.ui.UiHarness
import com.opentalk.android.ui.ViewModelTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OnboardingLogicTest : ViewModelTest() {
    @Test
    fun theStepsAreInTheDocumentedOrder() {
        assertEquals(
            listOf(
                OnboardingStep.MIC, OnboardingStep.NOTIFICATIONS, OnboardingStep.ACCESSIBILITY,
                OnboardingStep.OVERLAY, OnboardingStep.SPEECH_TO_TEXT, OnboardingStep.BATTERY,
            ),
            OnboardingLogic.steps(PermissionState(), false).map { it.step },
        )
    }

    @Test
    fun overlayIsRequiredUntilAccessibilityIsOnThenOptional() {
        fun overlay(p: PermissionState) = OnboardingLogic.steps(p, false).first { it.step == OnboardingStep.OVERLAY }
        assertEquals(StepStatus.REQUIRED, overlay(PermissionState(mic = true)).status)
        assertEquals(StepStatus.OPTIONAL, overlay(PermissionState(mic = true, accessibility = true)).status)
        assertTrue(overlay(PermissionState(accessibility = true)).canSkip)
        assertEquals(StepStatus.DONE, overlay(PermissionState(overlay = true)).status)
    }

    @Test
    fun accessibilityIsSkippableOnceOverlayIsGranted() {
        val a = OnboardingLogic.steps(PermissionState(overlay = true), false).first { it.step == OnboardingStep.ACCESSIBILITY }
        assertEquals(StepStatus.OPTIONAL, a.status)
    }

    @Test
    fun speechToTextAndBatteryAndNotificationsNeverBlockFinishing() {
        val s = OnboardingLogic.steps(PermissionState(mic = true, accessibility = true), sttConfigured = false)
        assertEquals(StepStatus.OPTIONAL, s.first { it.step == OnboardingStep.SPEECH_TO_TEXT }.status)
        assertEquals(StepStatus.OPTIONAL, s.first { it.step == OnboardingStep.BATTERY }.status)
        assertEquals(StepStatus.OPTIONAL, s.first { it.step == OnboardingStep.NOTIFICATIONS }.status)
        assertTrue(OnboardingLogic.canFinish(PermissionState(mic = true, accessibility = true)))
    }

    @Test
    fun finishingNeedsTheMicAndOneHost() {
        assertFalse(OnboardingLogic.canFinish(PermissionState()))
        assertFalse(OnboardingLogic.canFinish(PermissionState(accessibility = true)))
        assertFalse(OnboardingLogic.canFinish(PermissionState(mic = true)))
        assertTrue(OnboardingLogic.canFinish(PermissionState(mic = true, overlay = true)))
    }

    @Test
    fun accessibilityDetectionMatchesTheColonSeparatedSettingValue() {
        val raw = "com.other/com.other.Svc:com.opentalk.android/com.opentalk.android.service.OpenTalkAccessibilityService"
        assertTrue(AccessibilityServices.isEnabled(raw, "com.opentalk.android", "com.opentalk.android.service.OpenTalkAccessibilityService"))
        assertTrue(AccessibilityServices.isEnabled(raw, "com.opentalk.android", "com.opentalk.android.service.OpenTalkAccessibilityService".lowercase()))
        assertFalse(AccessibilityServices.isEnabled(null, "com.opentalk.android", "x.Y"))
        assertFalse(AccessibilityServices.isEnabled("com.other/com.other.Svc", "com.opentalk.android", "x.Y"))
    }

    @Test
    fun theViewModelRechecksOnRefreshAndEnablesFinishWhenGranted() {
        val h = UiHarness()
        val vm = OnboardingViewModel(h.deps())
        assertFalse(vm.state.value.canFinish)
        h.perms.state = PermissionState(mic = true, accessibility = true)
        vm.refresh()
        assertTrue(vm.state.value.canFinish)
    }

    @Test
    fun aFinalMicrophoneRefusalOffersTheAppSettingsAndStartsNothing() {
        val h = UiHarness()
        val vm = OnboardingViewModel(h.deps())
        vm.onMicResult(granted = false, shouldShowRationale = false) // the system will not ask again
        assertTrue(vm.state.value.micBlocked)
        assertEquals(0, h.bubble.starts)
    }

    @Test
    fun aFirstMicrophoneRefusalKeepsTheAllowButton() {
        val h = UiHarness()
        val vm = OnboardingViewModel(h.deps())
        vm.onMicResult(granted = false, shouldShowRationale = true) // since Android 11 the dialog comes back once
        assertFalse(vm.state.value.micBlocked)
        vm.onMicResult(granted = false, shouldShowRationale = false)
        assertTrue(vm.state.value.micBlocked)
    }

    @Test
    fun aRefusalIsFinalOnlyWhenTheSystemWillNotAskAgain() {
        assertFalse(OnboardingLogic.permanentlyDenied(granted = true, shouldShowRationale = false))
        assertFalse(OnboardingLogic.permanentlyDenied(granted = false, shouldShowRationale = true))
        assertTrue(OnboardingLogic.permanentlyDenied(granted = false, shouldShowRationale = false))
    }

    @Test
    fun aGrantedMicrophonePromotesAnAlreadyEnabledBubble() {
        val h = UiHarness(com.opentalk.android.model.OtConfig().let { it.copy(bubble = it.bubble.copy(enabled = true)) })
        val vm = OnboardingViewModel(h.deps())
        h.perms.state = PermissionState(mic = true)
        vm.onMicResult(granted = true, shouldShowRationale = false)
        assertEquals(1, h.bubble.starts)
    }

    @Test
    fun onlyOptionalStepsCanBeSkippedAndFinishPersistsOnboardingDone() {
        val h = UiHarness(permissions = PermissionState(mic = true, accessibility = true))
        val vm = OnboardingViewModel(h.deps())
        vm.skip(OnboardingStep.OVERLAY)
        vm.skip(OnboardingStep.MIC)
        assertEquals(setOf(OnboardingStep.OVERLAY), vm.state.value.skipped)
        vm.finish()
        assertTrue(h.restarted().bubble.onboardingDone)
    }
}
