package com.opentalk.android.ui.prefs

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.opentalk.android.R
import com.opentalk.android.api.ConfigRepository
import com.opentalk.android.api.HistoryStore
import com.opentalk.android.api.MicDevice
import com.opentalk.android.api.SecretStore
import com.opentalk.android.model.OtConfig
import com.opentalk.android.ui.BubbleLauncher
import com.opentalk.android.ui.UiDeps
import com.opentalk.android.ui.UiMessage
import com.opentalk.android.util.OtLog
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

// ---- Pure config writes of Preferences / Privacy (unit-tested through FakeConfigRepository) -------------

internal fun OtConfig.withTheme(v: String) = copy(theme = v)
internal fun OtConfig.withAudioCues(v: Boolean) = copy(audioCues = v)
internal fun OtConfig.withPauseMedia(v: Boolean) = copy(pauseMedia = v)
internal fun OtConfig.withAutoPaste(v: Boolean) = copy(autoPaste = v)
internal fun OtConfig.withKeepInClipboard(v: Boolean) = copy(keepInClipboard = v)
internal fun OtConfig.withSmartSpacing(v: Boolean) = copy(smartSpacing = v)
internal fun OtConfig.withShowAppBubble(v: Boolean) = copy(showAppBubble = v)
internal fun OtConfig.withMicDevice(id: Int?) = copy(micDeviceAndroid = id)
internal fun OtConfig.withBubbleSize(dp: Int) = copy(bubble = bubble.copy(sizeDp = SettingsChoices.clampBubbleSize(dp)))
internal fun OtConfig.withBubbleOpacity(v: Float) = copy(bubble = bubble.copy(opacity = SettingsChoices.clampBubbleOpacity(v)))
internal fun OtConfig.withHaptics(v: Boolean) = copy(bubble = bubble.copy(haptics = v))
internal fun OtConfig.withStartOnBoot(v: Boolean) = copy(bubble = bubble.copy(startOnBoot = v))
internal fun OtConfig.withHistoryEnabled(v: Boolean) = copy(historyEnabled = v)
internal fun OtConfig.withRetentionDays(days: Int) = copy(historyRetentionDays = days.coerceAtLeast(0))
internal fun OtConfig.withKeepFailedAudio(v: Boolean) = copy(keepFailedAudio = v)
internal fun OtConfig.withSaveDiscarded(v: Boolean) = copy(saveDiscarded = v)

/** "Reset app data": settings, history, dictionary, snippets and every saved key (desktop `reset_files`). */
object ResetLogic {
    suspend fun resetAll(config: ConfigRepository, history: HistoryStore, secrets: SecretStore, bubble: BubbleLauncher) {
        // Config first: it turns the bubble off, so the service does not restart from a stale "enabled".
        config.update { OtConfig() }
        bubble.stop()
        history.clear()
        SettingsChoices.allSecretNames.forEach(secrets::remove)
    }
}

/** State and actions behind Preferences, Privacy and About (they all edit the one config). */
class PrefsViewModel(private val deps: UiDeps) : ViewModel() {
    val config: StateFlow<OtConfig> = deps.config.config
    val versionName: String = deps.versionName

    private val mutableDevices = MutableStateFlow<List<MicDevice>>(emptyList())

    /** Input devices for the picker; call [refreshDevices] to re-read them. */
    val devices: StateFlow<List<MicDevice>> = mutableDevices

    private val mutableMessages = MutableSharedFlow<UiMessage>(extraBufferCapacity = 8)
    val messages: SharedFlow<UiMessage> = mutableMessages

    init {
        refreshDevices()
    }

    private fun edit(transform: (OtConfig) -> OtConfig) {
        viewModelScope.launch { deps.config.update(transform) }
    }

    fun refreshDevices() {
        mutableDevices.value = try {
            deps.micDevices.list()
        } catch (e: Exception) {
            OtLog.w(TAG, "mic list failed: ${e.javaClass.simpleName}")
            emptyList()
        }
    }

    fun setTheme(v: String) = edit { it.withTheme(v) }
    fun setAudioCues(v: Boolean) = edit { it.withAudioCues(v) }
    fun setPauseMedia(v: Boolean) = edit { it.withPauseMedia(v) }
    fun setAutoPaste(v: Boolean) = edit { it.withAutoPaste(v) }
    fun setKeepInClipboard(v: Boolean) = edit { it.withKeepInClipboard(v) }
    fun setSmartSpacing(v: Boolean) = edit { it.withSmartSpacing(v) }
    fun setShowAppBubble(v: Boolean) = edit { it.withShowAppBubble(v) }
    fun setLanguage(code: String) = edit { it.copy(language = code) }
    fun setMicDevice(id: Int?) = edit { it.withMicDevice(id) }
    fun setBubbleSize(dp: Int) = edit { it.withBubbleSize(dp) }
    fun setBubbleOpacity(v: Float) = edit { it.withBubbleOpacity(v) }
    fun setHaptics(v: Boolean) = edit { it.withHaptics(v) }
    fun setStartOnBoot(v: Boolean) = edit { it.withStartOnBoot(v) }

    fun setHistoryEnabled(v: Boolean) = edit { it.withHistoryEnabled(v) }
    fun setKeepFailedAudio(v: Boolean) = edit { it.withKeepFailedAudio(v) }
    fun setSaveDiscarded(v: Boolean) = edit { it.withSaveDiscarded(v) }

    /** Stores the retention and prunes older entries right away (0 keeps everything). */
    fun setRetentionDays(days: Int) {
        viewModelScope.launch {
            deps.config.update { it.withRetentionDays(days) }
            if (days > 0) deps.history.prune(days)
        }
    }

    fun clearHistory() {
        viewModelScope.launch {
            deps.history.clear()
            mutableMessages.tryEmit(UiMessage.Text(R.string.ui_hist_cleared))
        }
    }

    fun resetAppData() {
        viewModelScope.launch {
            ResetLogic.resetAll(deps.config, deps.history, deps.secrets, deps.bubble)
            mutableMessages.tryEmit(UiMessage.Text(R.string.ui_about_reset_done))
        }
    }

    private companion object {
        const val TAG = "PrefsViewModel"
    }
}
