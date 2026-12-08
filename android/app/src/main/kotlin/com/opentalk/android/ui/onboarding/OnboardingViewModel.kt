package com.opentalk.android.ui.onboarding

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.opentalk.android.ui.UiDeps
import com.opentalk.android.ui.stt.SttPicker
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class OnboardingUiState(
    val perms: PermissionState = PermissionState(),
    /** The pages, in order (fixed for the life of the screen so the page index never shifts). */
    val steps: List<StepState> = emptyList(),
    /** Index into [steps] of the page on screen. */
    val page: Int = 0,
    val canFinish: Boolean = false,
    /** The microphone request was refused for good: the system will not ask again, so offer the app settings. */
    val micBlocked: Boolean = false,
    val sttConfigured: Boolean = false,
    /** First setup after install: on its first page there is nothing to go back to, so no back arrow. */
    val firstRun: Boolean = false,
) {
    /** The back arrow leaves the first page only when the setup was opened from the app. */
    val showBack: Boolean get() = page > 0 || !firstRun
    val current: StepState? get() = steps.getOrNull(page)
    val isLast: Boolean get() = page >= steps.lastIndex
}

/** One page at a time; every status is checked again in `refresh()` (called from `onResume`). */
class OnboardingViewModel(private val deps: UiDeps) : ViewModel() {
    private val perms = MutableStateFlow(deps.permissions.read())
    private val firstRun = !deps.config.snapshot().bubble.onboardingDone

    /** Which pages exist is decided once, from the state at open time. */
    private val pages: List<OnboardingStep> = OnboardingLogic.steps(perms.value, sttConfigured = false).map { it.step }
    private val page = MutableStateFlow(0)
    private val micBlocked = MutableStateFlow(false)
    private val tick = MutableStateFlow(0)
    private var pageChosen = false

    val state: StateFlow<OnboardingUiState> = combine(perms, page, micBlocked, tick, deps.config.config) { p, index, blocked, _, cfg ->
        val sttOk = SttPicker.isConfigured(cfg, deps.stt.preflight(cfg), deps.onDevice.mode)
        val byStep = OnboardingLogic.steps(p, sttOk).associateBy { it.step }
        val steps = pages.map { byStep[it] ?: StepState(it, StepStatus.DONE) }
        if (!pageChosen) {
            pageChosen = true
            val first = OnboardingLogic.firstPage(steps, firstRun)
            if (first != index) page.value = first
        }
        OnboardingUiState(
            perms = p,
            steps = steps,
            page = index,
            canFinish = OnboardingLogic.canFinish(p),
            micBlocked = blocked && !p.mic,
            sttConfigured = sttOk,
            firstRun = firstRun,
        )
    }
        .flowOn(deps.computeDispatcher) // preflight decrypts the stored keys: not on Main
        .stateIn(viewModelScope, SharingStarted.Eagerly, OnboardingUiState(perms = perms.value))

    fun refresh() {
        deps.systemBubble.sync()
        perms.value = deps.permissions.read()
        tick.update { it + 1 }
    }

    fun next() {
        pageChosen = true
        page.update { (it + 1).coerceAtMost(pages.lastIndex) }
    }

    /** False when already on the first page (the screen then closes). */
    fun back(): Boolean {
        pageChosen = true
        if (page.value == 0) return false
        page.update { it - 1 }
        return true
    }

    /**
     * Result of the system microphone dialog. [shouldShowRationale] is the system's answer after the result: true after a
     * first refusal (the dialog can be shown again), false once the request is final.
     */
    fun onMicResult(granted: Boolean, shouldShowRationale: Boolean) {
        refresh()
        micBlocked.value = OnboardingLogic.permanentlyDenied(granted, shouldShowRationale)
        if (granted && deps.config.snapshot().bubble.enabled) deps.bubble.start()
    }

    fun onNotificationResult() = refresh()

    /** Turns the Android bubble on; false when notifications or the app's Bubbles setting must be allowed first. */
    fun turnOnSystemBubble(): Boolean = deps.systemBubble.turnOn().also { refresh() }

    fun bubbleSettingsIntent(): android.content.Intent = deps.systemBubble.settingsIntent()

    /**
     * Records that setup was completed once (Home then stops nagging) and turns the bubble on when it can run: the user
     * just granted what it needs, so it should be there when they leave.
     */
    fun finish() {
        val p = deps.permissions.read()
        val startBubble = p.canEnableBubble
        // The screen pops right after this call and clears the ViewModel: the write must not be cancelled with it.
        viewModelScope.launch {
            withContext(NonCancellable) {
                deps.config.update {
                    it.copy(bubble = it.bubble.copy(onboardingDone = true, enabled = it.bubble.enabled || startBubble, visible = true))
                }
                if (startBubble) deps.bubble.start()
            }
        }
    }
}
