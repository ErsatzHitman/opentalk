package com.opentalk.android.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.opentalk.android.api.OnDeviceMode
import com.opentalk.android.model.UiPhase
import com.opentalk.android.model.HistoryEntry
import com.opentalk.android.ui.UiDeps
import com.opentalk.android.ui.UiMessage
import com.opentalk.android.ui.history.copyToClipboard
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import com.opentalk.android.ui.history.HistoryLogic
import com.opentalk.android.ui.history.HistoryRow
import com.opentalk.android.ui.history.loadRegistries
import com.opentalk.android.ui.onboarding.PermissionState
import com.opentalk.android.ui.stt.SttPicker
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class HomeUiState(
    val status: HomeStatus = HomeStatus.READY,
    val bubbleEnabled: Boolean = false,
    /** The bubble that is on is Android's own (no special access), not the classic overlay bubble. */
    val systemBubble: Boolean = false,
    val perms: PermissionState = PermissionState(),
    val permissionsLost: Boolean = false,
    /** Speech-to-text is not set up: show the banner that opens the STT screen. */
    val sttNotConfigured: Boolean = false,
    /** The retry slot holds audio: show the Retry row. */
    val retryAvailable: Boolean = false,
    val recent: List<HistoryRow> = emptyList(),
    val onboardingDone: Boolean = false,
)

class HomeViewModel(private val deps: UiDeps) : ViewModel() {
    private val registries = loadRegistries(deps, "HomeViewModel")
    private val perms = MutableStateFlow(deps.permissions.read())
    private val tick = MutableStateFlow(0)

    @OptIn(ExperimentalCoroutinesApi::class)
    private val recent: StateFlow<List<HistoryRow>> = deps.history.changes.onStart { emit(Unit) }
        .flatMapLatest {
            flow {
                val entries = try {
                    deps.history.recentOk(RECENT_COUNT)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    com.opentalk.android.util.OtLog.w("HomeViewModel", "history unreadable: ${e.javaClass.simpleName}")
                    emptyList()
                }
                emit(HistoryLogic.rows(entries, deps.clock.nowMs(), deps.offsetOf, registries))
            }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val state: StateFlow<HomeUiState> = combine(
        deps.config.config,
        deps.controller.state,
        deps.controller.retryInfo,
        perms,
        combine(recent, tick) { rows, _ -> rows },
    ) { cfg, ui, retry, p, rows ->
        val onDevice: OnDeviceMode = deps.onDevice.mode
        HomeUiState(
            status = HomeLogic.status(ui.phase),
            bubbleEnabled = cfg.bubble.enabled || p.systemBubbleOn,
            systemBubble = !cfg.bubble.enabled && p.systemBubbleOn,
            perms = p,
            permissionsLost = HomeLogic.permissionsLost(cfg.bubble.enabled, p),
            sttNotConfigured = !SttPicker.isConfigured(cfg, deps.stt.preflight(cfg), onDevice),
            retryAvailable = retry != null && ui.phase == UiPhase.IDLE,
            recent = rows,
            onboardingDone = cfg.bubble.onboardingDone,
        )
    }
        // preflight reads the Keystore-backed secrets (file read + AES-GCM) and the registries (JNI): never on Main
        .flowOn(deps.computeDispatcher)
        .stateIn(viewModelScope, SharingStarted.Eagerly, deps.config.snapshot().let { HomeUiState(bubbleEnabled = it.bubble.enabled, onboardingDone = it.bubble.onboardingDone) })

    /** Re-reads permissions and speech-to-text availability (called on resume). */
    fun refresh() {
        perms.value = deps.permissions.read()
        tick.update { it + 1 }
        promoteIfEnabled()
    }

    /** After the microphone grant, a bubble that is already on is promoted to the microphone type (PLAN 12.3 2a). */
    private fun promoteIfEnabled() {
        val p = perms.value
        if (deps.config.snapshot().bubble.enabled && p.mic) deps.bubble.start()
    }

    /**
     * The enable-bubble switch. Turning it on is refused (and the config left alone) until the required
     * permissions are granted; the screen then opens the wizard.
     */
    fun setBubbleEnabled(on: Boolean): BubbleToggle {
        val current = deps.permissions.read()
        perms.value = current
        val result = HomeLogic.toggle(on, current) { deps.systemBubble.turnOn() }
        when (result) {
            BubbleToggle.NEEDS_SETUP -> Unit
            BubbleToggle.SYSTEM_ENABLED, BubbleToggle.NEEDS_BUBBLE_SETTINGS -> refresh()
            BubbleToggle.ENABLED -> {
                viewModelScope.launch {
                    deps.config.update { it.copy(bubble = it.bubble.copy(enabled = true, visible = true)) }
                    deps.bubble.start()
                }
            }
            BubbleToggle.DISABLED -> {
                deps.systemBubble.turnOff()
                refresh()
                viewModelScope.launch {
                    deps.config.update { it.copy(bubble = it.bubble.copy(enabled = false)) }
                    deps.bubble.stop()
                }
            }
        }
        return result
    }

    fun retryLast() = deps.controller.retryLast()

    /** Where notifications or bubbles are allowed for OpenTalk (the Android bubble needs both). */
    fun bubbleSettingsIntent(): android.content.Intent = deps.systemBubble.settingsIntent()

    private val mutableMessages = MutableSharedFlow<UiMessage>(extraBufferCapacity = 8)

    /** One-shot snackbar messages (copy result). */
    val messages: SharedFlow<UiMessage> = mutableMessages

    /** Copies a Recent row's text; the screen shows "Copied" or the failure message. */
    fun copy(entry: HistoryEntry) = deps.copyToClipboard(entry.text) { mutableMessages.tryEmit(it) }

    private companion object {
        const val RECENT_COUNT = 2
    }
}
