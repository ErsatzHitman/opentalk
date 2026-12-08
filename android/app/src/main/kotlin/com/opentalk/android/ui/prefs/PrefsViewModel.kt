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
import com.opentalk.android.ui.guardedStorage
import com.opentalk.android.util.OtLog
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// ---- Pure config writes of Preferences / Privacy (unit-tested through FakeConfigRepository) -------------

internal fun OtConfig.withTheme(v: String) = copy(theme = v)
internal fun OtConfig.withAudioCues(v: Boolean) = copy(audioCues = v)
internal fun OtConfig.withPauseMedia(v: Boolean) = copy(pauseMedia = v)
internal fun OtConfig.withAutoPaste(v: Boolean) = copy(autoPaste = v)
internal fun OtConfig.withKeepInClipboard(v: Boolean) = copy(keepInClipboard = v)
internal fun OtConfig.withSmartSpacing(v: Boolean) = copy(smartSpacing = v)
internal fun OtConfig.withShowAppBubble(v: Boolean) = copy(showAppBubble = v)
internal fun OtConfig.withMicDevice(id: Int?, key: String? = null) = copy(micDeviceAndroid = id, micDeviceKey = if (id == null) null else key)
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
    private const val TAG = "ResetLogic"

    /**
     * Resets everything it can: each step runs on its own, so one that fails (full disk, unreadable secrets file) does not
     * keep the others from running. False when any step failed; the caller says so instead of reporting a clean reset.
     * [leftovers] deletes the `*.bad` / `*.tmp` files the stores leave behind (desktop `RESET_FILES` lists `config.json.bad`).
     */
    suspend fun resetAll(
        config: ConfigRepository,
        history: HistoryStore,
        secrets: SecretStore,
        bubble: BubbleLauncher,
        leftovers: () -> Boolean = { true },
    ): Boolean {
        var ok = true
        val failed = { ok = false }
        // Config first: it turns the bubble off, so the service does not restart from a stale "enabled".
        guardedStorage(TAG, failed) { config.update { OtConfig() } }
        guardedStorage(TAG, failed) { bubble.stop() }
        guardedStorage(TAG, failed) { history.clear() }
        SettingsChoices.allSecretNames.forEach { name -> guardedStorage(TAG, failed) { secrets.remove(name) } }
        guardedStorage(TAG, failed) { if (!leftovers()) ok = false; Unit }
        return ok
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

    private val editor = com.opentalk.android.ui.ConfigEditor(viewModelScope, deps.config, TAG)

    private fun edit(transform: (OtConfig) -> OtConfig) = editor.edit(transform)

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
    /** Saves the chosen input with its stable key (the id alone changes across reconnects and reboots). */
    fun setMicDevice(id: Int?) {
        val key = devices.value.firstOrNull { it.id == id }?.key?.takeIf { it.isNotEmpty() }
        edit { it.withMicDevice(id, key) }
    }
    fun setBubbleSize(dp: Int) = edit { it.withBubbleSize(dp) }
    fun setBubbleOpacity(v: Float) = edit { it.withBubbleOpacity(v) }
    fun setHaptics(v: Boolean) = edit { it.withHaptics(v) }
    fun setStartOnBoot(v: Boolean) = edit { it.withStartOnBoot(v) }

    fun setHistoryEnabled(v: Boolean) = edit { it.withHistoryEnabled(v) }
    fun setKeepFailedAudio(v: Boolean) = edit { it.withKeepFailedAudio(v) }
    fun setSaveDiscarded(v: Boolean) = edit { it.withSaveDiscarded(v) }

    /** Stores the retention; the app-scoped `RetentionPruner` reacts to the change and prunes right away (0 keeps everything). */
    fun setRetentionDays(days: Int) = edit { it.withRetentionDays(days) }

    fun clearHistory() {
        viewModelScope.launch {
            val done = guardedStorage(TAG, { mutableMessages.tryEmit(UiMessage.Text(R.string.ui_err_history_clear)) }) {
                withContext(deps.ioDispatcher) { deps.history.clear() }
                true
            }
            if (done == true) mutableMessages.tryEmit(UiMessage.Text(R.string.ui_hist_cleared))
        }
    }

    fun resetAppData() {
        viewModelScope.launch {
            val ok = withContext(deps.ioDispatcher) {
                ResetLogic.resetAll(deps.config, deps.history, deps.secrets, deps.bubble, deps.deleteLeftovers)
            }
            mutableMessages.tryEmit(UiMessage.Text(if (ok) R.string.ui_about_reset_done else R.string.ui_err_reset_partial))
        }
    }

    private companion object {
        const val TAG = "PrefsViewModel"
    }
}
