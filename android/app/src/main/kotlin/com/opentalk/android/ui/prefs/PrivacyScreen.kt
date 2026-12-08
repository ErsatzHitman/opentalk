package com.opentalk.android.ui.prefs

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.opentalk.android.R
import com.opentalk.android.model.OtConfig
import com.opentalk.android.ui.OpenTalkTheme
import com.opentalk.android.ui.components.ChoiceOption
import com.opentalk.android.ui.components.ChoiceSheet
import com.opentalk.android.ui.components.ConfirmDialog
import com.opentalk.android.ui.components.NoteText
import com.opentalk.android.ui.components.ScreenScaffold
import com.opentalk.android.ui.components.SectionHeader
import com.opentalk.android.ui.components.SettingSwitchRow
import com.opentalk.android.ui.components.SettingValueRow
import com.opentalk.android.ui.components.rememberMessageHost
import com.opentalk.android.ui.uiViewModel

class PrivacyActions(
    val onHistoryEnabled: (Boolean) -> Unit = {},
    val onRetention: (Int) -> Unit = {},
    val onKeepFailedAudio: (Boolean) -> Unit = {},
    val onSaveDiscarded: (Boolean) -> Unit = {},
    val onClearHistory: () -> Unit = {},
)

/** Privacy & data (route `privacy`). */
@Composable
fun PrivacyScreen(onBack: () -> Unit) {
    val vm = uiViewModel { PrefsViewModel(it) }
    val cfg by vm.config.collectAsStateWithLifecycle()
    val host = rememberMessageHost(vm.messages)
    ScreenScaffold(title = stringResource(R.string.ui_privacy_title), onBack = onBack, snackbarHostState = host) { padding ->
        Column(Modifier.padding(padding).verticalScroll(rememberScrollState())) {
            PrivacyContent(
                cfg,
                PrivacyActions(vm::setHistoryEnabled, vm::setRetentionDays, vm::setKeepFailedAudio, vm::setSaveDiscarded, vm::clearHistory),
            )
        }
    }
}

@Composable
fun PrivacyContent(cfg: OtConfig, actions: PrivacyActions, modifier: Modifier = Modifier) {
    var retentionSheet by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    Column(modifier) {
        SectionHeader(stringResource(R.string.ui_privacy_history))
        NoteText(stringResource(R.string.ui_privacy_history_note))
        SettingSwitchRow(
            title = stringResource(R.string.ui_privacy_save_history),
            description = stringResource(R.string.ui_privacy_save_history_desc),
            checked = cfg.historyEnabled,
            onCheckedChange = actions.onHistoryEnabled,
        )
        if (cfg.historyEnabled) {
            SettingValueRow(
                title = stringResource(R.string.ui_privacy_retention),
                value = stringResource(SettingsChoices.retentionLabel(cfg.historyRetentionDays)),
                onClick = { retentionSheet = true },
            )
            if (cfg.historyRetentionDays > 0) NoteText(stringResource(R.string.ui_privacy_retention_note))
        }

        SectionHeader(stringResource(R.string.ui_privacy_recordings))
        NoteText(stringResource(R.string.ui_privacy_audio_note))
        SettingSwitchRow(
            title = stringResource(R.string.ui_privacy_keep_failed),
            description = stringResource(R.string.ui_privacy_keep_failed_desc),
            checked = cfg.keepFailedAudio,
            onCheckedChange = actions.onKeepFailedAudio,
        )
        SettingSwitchRow(
            title = stringResource(R.string.ui_privacy_save_discarded),
            description = stringResource(R.string.ui_privacy_save_discarded_desc),
            checked = cfg.saveDiscarded,
            onCheckedChange = actions.onSaveDiscarded,
        )

        SectionHeader(stringResource(R.string.ui_privacy_your_data))
        OutlinedButton(onClick = { confirmClear = true }, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            Text(stringResource(R.string.ui_hist_clear))
        }
    }
    if (retentionSheet) {
        ChoiceSheet(
            title = stringResource(R.string.ui_privacy_retention),
            options = SettingsChoices.retention.map { ChoiceOption(it.first.toString(), stringResource(it.second)) },
            selectedId = SettingsChoices.retention[SettingsChoices.retentionIndex(cfg.historyRetentionDays)].first.toString(),
            onSelect = {
                actions.onRetention(it.toInt())
                retentionSheet = false
            },
            onDismiss = { retentionSheet = false },
        )
    }
    if (confirmClear) {
        ConfirmDialog(
            title = stringResource(R.string.ui_hist_clear_title),
            body = stringResource(R.string.ui_hist_clear_body),
            confirmLabel = stringResource(R.string.ui_clear_all),
            onConfirm = {
                confirmClear = false
                actions.onClearHistory()
            },
            onDismiss = { confirmClear = false },
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun PrivacyScreenPreview() {
    OpenTalkTheme {
        ScreenScaffold(title = stringResource(R.string.ui_privacy_title), onBack = {}) { padding ->
            Column(Modifier.padding(padding).verticalScroll(rememberScrollState())) {
                PrivacyContent(OtConfig(historyRetentionDays = 30), PrivacyActions())
            }
        }
    }
}
