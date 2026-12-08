package com.opentalk.android.ui.onboarding

import android.app.AppOpsManager
import com.opentalk.android.model.OtConfig
import com.opentalk.android.ui.UiHarness
import com.opentalk.android.ui.ViewModelTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OnboardingLogicTest : ViewModelTest() {
    private fun steps(p: PermissionState, stt: Boolean = false, sdk: Int = 34) = OnboardingLogic.steps(p, stt, sdk)
    private fun status(p: PermissionState, step: OnboardingStep, sdk: Int = 34) = steps(p, sdk = sdk).first { it.step == step }.status

    @Test
    fun thePagesAreInOrder() {
        assertEquals(
            listOf(
                OnboardingStep.WELCOME, OnboardingStep.MIC, OnboardingStep.NOTIFICATIONS, OnboardingStep.BUBBLE,
                OnboardingStep.TYPING, OnboardingStep.SPEECH_TO_TEXT, OnboardingStep.DONE,
            ),
            steps(PermissionState()).map { it.step },
        )
    }

    @Test
    fun notificationsAreAPageOnlyWhereAndroidAsksOrWhenTheyAreOff() {
        assertTrue(steps(PermissionState(notifications = true), sdk = 33).any { it.step == OnboardingStep.NOTIFICATIONS })
        assertFalse(steps(PermissionState(notifications = true), sdk = 31).any { it.step == OnboardingStep.NOTIFICATIONS })
        assertTrue(steps(PermissionState(notifications = false), sdk = 31).any { it.step == OnboardingStep.NOTIFICATIONS })
    }

    @Test
    fun onlyTheMicrophoneIsRequired() {
        val s = steps(PermissionState())
        assertEquals(listOf(OnboardingStep.MIC), s.filter { it.status == StepStatus.REQUIRED }.map { it.step })
        assertTrue(s.first { it.step == OnboardingStep.BUBBLE }.canSkip)
        assertTrue(s.first { it.step == OnboardingStep.TYPING }.canSkip)
        assertTrue(s.first { it.step == OnboardingStep.SPEECH_TO_TEXT }.canSkip)
    }

    @Test
    fun theBubblePageIsDoneWithOverlayOrAccessibility() {
        assertEquals(StepStatus.DONE, status(PermissionState(overlay = true), OnboardingStep.BUBBLE))
        assertEquals(StepStatus.DONE, status(PermissionState(accessibility = true), OnboardingStep.BUBBLE))
        assertEquals(StepStatus.OPTIONAL, status(PermissionState(keyboard = true), OnboardingStep.BUBBLE))
    }

    @Test
    fun theAndroidBubbleCompletesTheBubblePageAndIsEnoughToDictate() {
        val shown = PermissionState(mic = true, systemBubbleSupported = true, systemBubbleOn = true, systemBubbleAllowed = true)
        assertEquals(StepStatus.DONE, status(shown, OnboardingStep.BUBBLE))
        assertTrue(OnboardingLogic.canFinish(shown))
        // turned on but Android does not show bubbles for the app yet
        val blocked = shown.copy(systemBubbleAllowed = false)
        assertEquals(StepStatus.OPTIONAL, status(blocked, OnboardingStep.BUBBLE))
        assertFalse(OnboardingLogic.canFinish(blocked))
    }

    @Test
    fun theTypingPageIsDoneWithTheKeyboardOrAccessibility() {
        assertEquals(StepStatus.DONE, status(PermissionState(keyboard = true), OnboardingStep.TYPING))
        assertEquals(StepStatus.DONE, status(PermissionState(accessibility = true), OnboardingStep.TYPING))
        assertEquals(StepStatus.OPTIONAL, status(PermissionState(overlay = true), OnboardingStep.TYPING))
    }

    @Test
    fun finishingNeedsTheMicAndTheBubbleOrTheKeyboard() {
        assertFalse(OnboardingLogic.canFinish(PermissionState()))
        assertFalse(OnboardingLogic.canFinish(PermissionState(keyboard = true)))
        assertFalse(OnboardingLogic.canFinish(PermissionState(mic = true)))
        assertTrue(OnboardingLogic.canFinish(PermissionState(mic = true, overlay = true)))
        assertTrue(OnboardingLogic.canFinish(PermissionState(mic = true, accessibility = true)))
        // the voice keyboard alone needs no restricted setting and is enough to dictate
        assertTrue(OnboardingLogic.canFinish(PermissionState(mic = true, keyboard = true)))
    }

    @Test
    fun aFreshInstallStartsAtTheWelcomeAndALaterVisitAtTheFirstOpenPage() {
        assertEquals(0, OnboardingLogic.firstPage(steps(PermissionState(notifications = true)), firstRun = true))
        // mid-setup (the microphone is already allowed): a fresh install resumes where it left off, not at the welcome
        val s = steps(PermissionState(mic = true, notifications = true))
        assertEquals(s.indexOfFirst { it.step == OnboardingStep.BUBBLE }, OnboardingLogic.firstPage(s, firstRun = true))
        assertEquals(s.indexOfFirst { it.step == OnboardingStep.BUBBLE }, OnboardingLogic.firstPage(s, firstRun = false))
        val all = steps(PermissionState(mic = true, notifications = true, overlay = true, keyboard = true), stt = true)
        assertEquals(all.lastIndex, OnboardingLogic.firstPage(all, firstRun = false))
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
    fun keyboardDetectionIgnoresTheSubtypeIdsOfEnabledInputMethods() {
        val raw = "com.google.android.inputmethod.latin/com.android.inputmethod.latin.LatinIME;-921088104:" +
            "com.opentalk.android/.ime.VoiceKeyboardService;1891618174"
        assertTrue(AccessibilityServices.isEnabled(raw, "com.opentalk.android", "com.opentalk.android.ime.VoiceKeyboardService"))
        assertFalse(AccessibilityServices.isEnabled("com.x/.Ime;1", "com.opentalk.android", "com.opentalk.android.ime.VoiceKeyboardService"))
    }

    @Test
    fun restrictedSettingsFollowTheAppOpThenTheInstallSource() {
        val a11y = RestrictedSwitch.ACCESSIBILITY
        val overlay = RestrictedSwitch.OVERLAY
        // before Android 13 nothing is restricted; overlay only from Android 15
        assertEquals(Restriction.NONE, RestrictedSettings.classify(a11y, 32, null, 4))
        assertEquals(Restriction.NONE, RestrictedSettings.classify(overlay, 34, null, 4))
        // the app op, when Android exposes it, decides
        assertEquals(Restriction.NONE, RestrictedSettings.classify(a11y, 33, AppOpsManager.MODE_ALLOWED, 4))
        assertEquals(Restriction.BLOCKED, RestrictedSettings.classify(a11y, 33, AppOpsManager.MODE_ERRORED, 4))
        assertEquals(Restriction.BLOCKED, RestrictedSettings.classify(a11y, 34, AppOpsManager.MODE_IGNORED, 2))
        // otherwise an APK opened from a file (local or downloaded) is assumed blocked; store and adb installs are not
        assertEquals(Restriction.LIKELY, RestrictedSettings.classify(overlay, 35, AppOpsManager.MODE_DEFAULT, 3))
        assertEquals(Restriction.LIKELY, RestrictedSettings.classify(a11y, 35, null, 4))
        assertEquals(Restriction.NONE, RestrictedSettings.classify(a11y, 35, null, 2))
        assertEquals(Restriction.NONE, RestrictedSettings.classify(a11y, 35, null, null))
    }

    @Test
    fun theViewModelRechecksOnRefreshAndEnablesFinishWhenGranted() {
        val h = UiHarness()
        val vm = OnboardingViewModel(h.deps())
        assertFalse(vm.state.value.canFinish)
        h.perms.state = PermissionState(mic = true, keyboard = true)
        vm.refresh()
        assertTrue(vm.state.value.canFinish)
    }

    @Test
    fun pagesMoveForwardAndBackAndTheFirstBackLeaves() {
        val h = UiHarness()
        val vm = OnboardingViewModel(h.deps())
        assertEquals(OnboardingStep.WELCOME, vm.state.value.current?.step)
        vm.next()
        assertEquals(OnboardingStep.MIC, vm.state.value.current?.step)
        assertTrue(vm.back())
        assertFalse(vm.back())
        repeat(20) { vm.next() }
        assertTrue(vm.state.value.isLast)
        assertEquals(OnboardingStep.DONE, vm.state.value.current?.step)
    }

    @Test
    fun theSetOfPagesDoesNotChangeWhileTheScreenIsOpen() {
        val h = UiHarness()
        val vm = OnboardingViewModel(h.deps())
        val before = vm.state.value.steps.map { it.step }
        h.perms.state = PermissionState(mic = true, notifications = true, overlay = true)
        vm.refresh()
        assertEquals(before, vm.state.value.steps.map { it.step })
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
        val h = UiHarness(OtConfig().let { it.copy(bubble = it.bubble.copy(enabled = true)) })
        val vm = OnboardingViewModel(h.deps())
        h.perms.state = PermissionState(mic = true)
        vm.onMicResult(granted = true, shouldShowRationale = false)
        assertEquals(1, h.bubble.starts)
    }

    @Test
    fun finishingPersistsOnboardingDoneAndTurnsOnABubbleThatCanRun() {
        val h = UiHarness(permissions = PermissionState(mic = true, overlay = true))
        val vm = OnboardingViewModel(h.deps())
        vm.finish()
        val cfg = h.restarted()
        assertTrue(cfg.bubble.onboardingDone)
        assertTrue(cfg.bubble.enabled)
        assertEquals(1, h.bubble.starts)
    }

    @Test
    fun finishingWithOnlyTheKeyboardLeavesTheBubbleOff() {
        val h = UiHarness(permissions = PermissionState(mic = true, keyboard = true))
        val vm = OnboardingViewModel(h.deps())
        vm.finish()
        val cfg = h.restarted()
        assertTrue(cfg.bubble.onboardingDone)
        assertFalse(cfg.bubble.enabled)
        assertEquals(0, h.bubble.starts)
    }
}
