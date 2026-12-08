package com.opentalk.android.ui.prefs

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.opentalk.android.R
import com.opentalk.android.api.MicDevice
import com.opentalk.android.model.OtConfig
import com.opentalk.android.ui.OpenTalkTheme
import com.opentalk.android.ui.components.ChoiceOption
import com.opentalk.android.ui.components.ChoiceSheet
import com.opentalk.android.ui.components.NoteText
import com.opentalk.android.ui.components.ScreenScaffold
import com.opentalk.android.ui.components.SectionHeader
import com.opentalk.android.ui.components.SettingNavRow
import com.opentalk.android.ui.components.SettingSwitchRow
import com.opentalk.android.ui.components.SettingValueRow
import com.opentalk.android.ui.uiViewModel

class PrefsActions(
    val onTheme: (String) -> Unit = {},
    val onAudioCues: (Boolean) -> Unit = {},
    val onPauseMedia: (Boolean) -> Unit = {},
    val onAutoPaste: (Boolean) -> Unit = {},
    val onKeepInClipboard: (Boolean) -> Unit = {},
    val onSmartSpacing: (Boolean) -> Unit = {},
    val onShowAppBubble: (Boolean) -> Unit = {},
    val onLanguage: (String) -> Unit = {},
    val onMicDevice: (Int?) -> Unit = {},
    val onRefreshDevices: () -> Unit = {},
    val onBubbleSize: (Int) -> Unit = {},
    val onBubbleOpacity: (Float) -> Unit = {},
    val onHaptics: (Boolean) -> Unit = {},
    val onStartOnBoot: (Boolean) -> Unit = {},
    val onBattery: () -> Unit = {},
)

private fun PrefsViewModel.actions() = PrefsActions(
    onTheme = this::setTheme,
    onAudioCues = this::setAudioCues,
    onPauseMedia = this::setPauseMedia,
    onAutoPaste = this::setAutoPaste,
    onKeepInClipboard = this::setKeepInClipboard,
    onSmartSpacing = this::setSmartSpacing,
    onShowAppBubble = this::setShowAppBubble,
    onLanguage = this::setLanguage,
    onMicDevice = this::setMicDevice,
    onRefreshDevices = this::refreshDevices,
    onBubbleSize = this::setBubbleSize,
    onBubbleOpacity = this::setBubbleOpacity,
    onHaptics = this::setHaptics,
    onStartOnBoot = this::setStartOnBoot,
)

private const val DEFAULT_MIC_ID = "default"

/** Preferences (route `prefs`). */
@Composable
fun PreferencesScreen(onBack: () -> Unit) {
    val vm = uiViewModel { PrefsViewModel(it) }
    val cfg by vm.config.collectAsStateWithLifecycle()
    val devices by vm.devices.collectAsStateWithLifecycle()
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { vm.refreshDevices() }
    val context = androidx.compose.ui.platform.LocalContext.current
    ScreenScaffold(title = stringResource(R.string.ui_prefs_title), onBack = onBack) { padding ->
        Column(Modifier.padding(padding).verticalScroll(rememberScrollState())) {
            val base = vm.actions()
            PreferencesContent(
                cfg,
                devices,
                PrefsActions(
                    onTheme = base.onTheme, onAudioCues = base.onAudioCues, onPauseMedia = base.onPauseMedia,
                    onAutoPaste = base.onAutoPaste, onKeepInClipboard = base.onKeepInClipboard, onSmartSpacing = base.onSmartSpacing,
                    onShowAppBubble = base.onShowAppBubble, onLanguage = base.onLanguage, onMicDevice = base.onMicDevice,
                    onRefreshDevices = base.onRefreshDevices, onBubbleSize = base.onBubbleSize, onBubbleOpacity = base.onBubbleOpacity,
                    onHaptics = base.onHaptics, onStartOnBoot = base.onStartOnBoot,
                    onBattery = {
                        try {
                            context.startActivity(com.opentalk.android.ui.onboarding.PermissionIntents.batterySettings())
                        } catch (e: android.content.ActivityNotFoundException) {
                            // no battery screen on this phone
                        }
                    },
                ),
            )
        }
    }
}

@Composable
fun PreferencesContent(cfg: OtConfig, devices: List<MicDevice>, actions: PrefsActions, modifier: Modifier = Modifier) {
    var themeSheet by remember { mutableStateOf(false) }
    var languageSheet by remember { mutableStateOf(false) }
    var micSheet by remember { mutableStateOf(false) }

    Column(modifier) {
        SectionHeader(stringResource(R.string.ui_prefs_appearance))
        SettingValueRow(
            title = stringResource(R.string.ui_prefs_theme),
            value = stringResource(SettingsChoices.themes.firstOrNull { it.first == cfg.theme }?.second ?: R.string.ui_theme_auto),
            onClick = { themeSheet = true },
        )

        SectionHeader(stringResource(R.string.ui_prefs_dictation))
        SettingSwitchRow(stringResource(R.string.ui_prefs_cues), cfg.audioCues, actions.onAudioCues, description = stringResource(R.string.ui_prefs_cues_desc))
        SettingSwitchRow(stringResource(R.string.ui_prefs_pause_media), cfg.pauseMedia, actions.onPauseMedia, description = stringResource(R.string.ui_prefs_pause_media_desc))
        SettingSwitchRow(stringResource(R.string.ui_prefs_auto_paste), cfg.autoPaste, actions.onAutoPaste, description = stringResource(R.string.ui_prefs_auto_paste_desc))
        SettingSwitchRow(stringResource(R.string.ui_prefs_keep_clipboard), cfg.keepInClipboard, actions.onKeepInClipboard, description = stringResource(R.string.ui_prefs_keep_clipboard_desc))
        SettingSwitchRow(stringResource(R.string.ui_prefs_smart_spacing), cfg.smartSpacing, actions.onSmartSpacing, description = stringResource(R.string.ui_prefs_smart_spacing_desc))
        SettingSwitchRow(stringResource(R.string.ui_prefs_show_app_bubble), cfg.showAppBubble, actions.onShowAppBubble, description = stringResource(R.string.ui_prefs_show_app_bubble_desc))

        SectionHeader(stringResource(R.string.ui_prefs_language_section))
        SettingValueRow(
            title = stringResource(R.string.ui_prefs_language),
            value = Languages.labelOf(cfg.language),
            description = stringResource(R.string.ui_prefs_language_note),
            onClick = { languageSheet = true },
        )

        SectionHeader(stringResource(R.string.ui_prefs_mic_section))
        val micValue = when (val c = SettingsChoices.micChoice(cfg.micDeviceAndroid, devices, cfg.micDeviceKey)) {
            SettingsChoices.MicChoice.SystemDefault -> stringResource(R.string.ui_prefs_mic_default)
            SettingsChoices.MicChoice.Unavailable -> stringResource(R.string.ui_prefs_mic_unavailable)
            is SettingsChoices.MicChoice.Device -> c.label
        }
        SettingValueRow(
            title = stringResource(R.string.ui_prefs_mic),
            value = micValue,
            onClick = {
                actions.onRefreshDevices()
                micSheet = true
            },
        )
        TextButton(onClick = actions.onRefreshDevices, modifier = Modifier.padding(horizontal = 8.dp)) {
            Text(stringResource(R.string.ui_prefs_mic_refresh))
        }

        SectionHeader(stringResource(R.string.ui_prefs_bubble_section))
        BubbleSlider(
            title = stringResource(R.string.ui_prefs_bubble_size),
            valueLabel = stringResource(R.string.ui_prefs_bubble_size_value, cfg.bubble.sizeDp),
            value = cfg.bubble.sizeDp.toFloat(),
            range = SettingsChoices.BUBBLE_SIZE_MIN.toFloat()..SettingsChoices.BUBBLE_SIZE_MAX.toFloat(),
            steps = SettingsChoices.BUBBLE_SIZE_MAX - SettingsChoices.BUBBLE_SIZE_MIN - 1,
            onCommit = { actions.onBubbleSize(it.toInt()) },
        )
        BubbleSlider(
            title = stringResource(R.string.ui_prefs_bubble_opacity),
            valueLabel = stringResource(R.string.ui_prefs_bubble_opacity_value, (cfg.bubble.opacity * 100).toInt()),
            value = cfg.bubble.opacity,
            range = SettingsChoices.BUBBLE_OPACITY_MIN..SettingsChoices.BUBBLE_OPACITY_MAX,
            steps = 0,
            onCommit = actions.onBubbleOpacity,
        )
        SettingSwitchRow(stringResource(R.string.ui_prefs_haptics), cfg.bubble.haptics, actions.onHaptics, description = stringResource(R.string.ui_prefs_haptics_desc))

        SectionHeader(stringResource(R.string.ui_prefs_startup))
        SettingSwitchRow(stringResource(R.string.ui_prefs_boot), cfg.bubble.startOnBoot, actions.onStartOnBoot, description = stringResource(R.string.ui_prefs_boot_desc))
        NoteText(stringResource(R.string.ui_prefs_boot_note))
        SettingNavRow(
            title = stringResource(R.string.ui_prefs_battery),
            description = stringResource(R.string.ui_prefs_battery_desc),
            onClick = actions.onBattery,
        )
    }

    if (themeSheet) {
        ChoiceSheet(
            title = stringResource(R.string.ui_prefs_theme),
            options = SettingsChoices.themes.map { ChoiceOption(it.first, stringResource(it.second)) },
            selectedId = cfg.theme,
            onSelect = {
                actions.onTheme(it)
                themeSheet = false
            },
            onDismiss = { themeSheet = false },
        )
    }
    if (languageSheet) {
        ChoiceSheet(
            title = stringResource(R.string.ui_prefs_language),
            options = Languages.all.map { ChoiceOption(it.code, it.label) },
            selectedId = cfg.language,
            onSelect = {
                actions.onLanguage(it)
                languageSheet = false
            },
            onDismiss = { languageSheet = false },
        )
    }
    if (micSheet) {
        val options = listOf(ChoiceOption(DEFAULT_MIC_ID, stringResource(R.string.ui_prefs_mic_default))) +
            devices.map { ChoiceOption(it.id.toString(), it.label) }
        ChoiceSheet(
            title = stringResource(R.string.ui_prefs_mic),
            options = options,
            selectedId = (if (cfg.micDeviceAndroid == null && cfg.micDeviceKey == null) DEFAULT_MIC_ID else com.opentalk.android.audio.MicDevices.resolveId(cfg.micDeviceKey, cfg.micDeviceAndroid, devices)?.toString()),
            onSelect = {
                actions.onMicDevice(it.toIntOrNull())
                micSheet = false
            },
            onDismiss = { micSheet = false },
        )
    }
}

/** A slider that previews while dragging and writes the config once when released. */
@Composable
private fun BubbleSlider(
    title: String,
    valueLabel: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    steps: Int,
    onCommit: (Float) -> Unit,
) {
    var dragging by remember { mutableStateOf<Float?>(null) }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        Text("$title: $valueLabel")
        Slider(
            value = dragging ?: value,
            onValueChange = { dragging = it },
            onValueChangeFinished = {
                dragging?.let(onCommit)
                dragging = null
            },
            valueRange = range,
            steps = steps,
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun PreferencesScreenPreview() {
    OpenTalkTheme {
        ScreenScaffold(title = stringResource(R.string.ui_prefs_title), onBack = {}) { padding ->
            Column(Modifier.padding(padding).verticalScroll(rememberScrollState())) {
                PreferencesContent(OtConfig(language = "de"), listOf(MicDevice(7, "USB headset", 3)), PrefsActions())
            }
        }
    }
}
