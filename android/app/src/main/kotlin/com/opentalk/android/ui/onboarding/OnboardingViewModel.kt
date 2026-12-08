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

data class OnboardingUiState(
    val perms: PermissionState = PermissionState(),
    val steps: List<StepState> = emptyList(),
    /** Optional steps the user chose to skip (UI only; never persisted). */
    val skipped: Set<OnboardingStep> = emptySet(),
    val canFinish: Boolean = false,
    /** The microphone request was refused: the system will not ask again, so offer the app settings. */
    val micBlocked: Boolean = false,
)

/** Re-checks every status in `refresh()` (called from `onResume`). */
class OnboardingViewModel(private val deps: UiDeps) : ViewModel() {
    private val perms = MutableStateFlow(deps.permissions.read())
    private val skipped = MutableStateFlow<Set<OnboardingStep>>(emptySet())
    private val micBlocked = MutableStateFlow(false)
    private val tick = MutableStateFlow(0)

    val state: StateFlow<OnboardingUiState> = combine(perms, skipped, micBlocked, tick, deps.config.config) { p, s, blocked, _, cfg ->
        val sttOk = SttPicker.isConfigured(cfg, deps.stt.preflight(cfg), deps.onDevice.mode)
        OnboardingUiState(
            perms = p,
            steps = OnboardingLogic.steps(p, sttOk),
            skipped = s,
            canFinish = OnboardingLogic.canFinish(p),
            micBlocked = blocked && !p.mic,
        )
    }
        .flowOn(deps.computeDispatcher) // preflight decrypts the stored keys: not on Main
        .stateIn(viewModelScope, SharingStarted.Eagerly, OnboardingUiState(perms = perms.value))

    fun refresh() {
        perms.value = deps.permissions.read()
        tick.update { it + 1 }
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

    fun skip(step: OnboardingStep) {
        if (state.value.steps.firstOrNull { it.step == step }?.canSkip == true) skipped.update { it + step }
    }

    /** Records that the wizard was completed once (Home then stops nagging). */
    fun finish() {
        // The screen pops right after this call and clears the ViewModel: the write must not be cancelled with it.
        viewModelScope.launch(NonCancellable) { deps.config.update { it.copy(bubble = it.bubble.copy(onboardingDone = true)) } }
    }
}
