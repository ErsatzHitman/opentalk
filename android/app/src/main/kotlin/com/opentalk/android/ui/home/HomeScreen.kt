package com.opentalk.android.ui.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.opentalk.android.R
import com.opentalk.android.model.HistoryEntry
import com.opentalk.android.ui.OpenTalkTheme
import com.opentalk.android.ui.components.BannerTone
import com.opentalk.android.ui.components.ScreenScaffold
import com.opentalk.android.ui.components.SectionHeader
import com.opentalk.android.ui.components.SettingNavRow
import com.opentalk.android.ui.components.SettingSwitchRow
import com.opentalk.android.ui.components.StatusBanner
import com.opentalk.android.ui.components.rememberMessageHost
import com.opentalk.android.ui.history.HistoryRow
import com.opentalk.android.ui.history.HistoryRowItem
import com.opentalk.android.ui.onboarding.PermissionState
import com.opentalk.android.ui.uiViewModel
import com.opentalk.android.util.Routes
import kotlinx.coroutines.launch

class HomeActions(
    val onToggleBubble: (Boolean) -> Unit = {},
    val onRetry: () -> Unit = {},
    val onNavigate: (String) -> Unit = {},
    val onOpenEntry: (Long) -> Unit = {},
    val onCopy: (HistoryEntry) -> Unit = {},
)

/** Home (route `home`). [onNavigate] receives a `Routes` constant. */
@Composable
fun HomeScreen(onNavigate: (String) -> Unit, onOpenEntry: (Long) -> Unit) {
    val vm = uiViewModel { HomeViewModel(it) }
    val state by vm.state.collectAsStateWithLifecycle()
    val host = rememberMessageHost(vm.messages)
    val context = androidx.compose.ui.platform.LocalContext.current
    val needsSetup = stringResource(R.string.ui_home_needs_setup)
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { vm.refresh() }
    ScreenScaffold(title = stringResource(R.string.app_name), onBack = null, snackbarHostState = host) { padding ->
        Column(Modifier.padding(padding).verticalScroll(rememberScrollState())) {
            HomeContent(
                state = state,
                actions = HomeActions(
                    onToggleBubble = { on ->
                        if (vm.setBubbleEnabled(on) == BubbleToggle.NEEDS_SETUP) {
                            // a snackbar would die with this screen: the wizard opens right now, so tell the user with a toast
                            android.widget.Toast.makeText(context, needsSetup, android.widget.Toast.LENGTH_LONG).show()
                            onNavigate(Routes.ONBOARDING)
                        }
                    },
                    onRetry = vm::retryLast,
                    onNavigate = onNavigate,
                    onOpenEntry = onOpenEntry,
                    onCopy = vm::copy,
                ),
            )
        }
    }
}

@Composable
fun HomeContent(state: HomeUiState, actions: HomeActions, modifier: Modifier = Modifier) {
    Column(modifier) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            AssistChip(onClick = {}, enabled = false, label = { Text(stringResource(state.status.label)) })
        }
        if (state.sttNotConfigured) {
            StatusBanner(
                stringResource(R.string.ui_home_stt_banner),
                tone = BannerTone.WARNING,
                actionLabel = stringResource(R.string.ui_home_stt_banner_action),
                onAction = { actions.onNavigate(Routes.STT) },
            )
        }
        if (state.permissionsLost) {
            StatusBanner(
                stringResource(R.string.ui_home_permissions_lost),
                tone = BannerTone.ERROR,
                actionLabel = stringResource(R.string.ui_home_open_setup),
                onAction = { actions.onNavigate(Routes.ONBOARDING) },
            )
        }
        SettingSwitchRow(
            title = stringResource(R.string.ui_home_bubble),
            description = stringResource(if (state.perms.canEnableBubble) R.string.ui_home_bubble_desc else R.string.ui_home_bubble_desc_setup),
            checked = state.bubbleEnabled,
            onCheckedChange = actions.onToggleBubble,
        )
        if (state.retryAvailable) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.ui_home_retry_title), style = MaterialTheme.typography.bodyLarge)
                    Text(
                        stringResource(R.string.ui_home_retry_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Button(onClick = actions.onRetry) { Text(stringResource(R.string.ui_home_retry)) }
            }
        }
        SettingNavRow(
            title = stringResource(R.string.ui_home_setup_guide),
            description = stringResource(if (state.onboardingDone) R.string.ui_home_setup_guide_done else R.string.ui_home_setup_guide_todo),
            onClick = { actions.onNavigate(Routes.ONBOARDING) },
        )

        if (state.recent.isNotEmpty()) {
            SectionHeader(stringResource(R.string.ui_home_recent))
            state.recent.forEach { row ->
                HistoryRowItem(row, onOpen = { actions.onOpenEntry(row.entry.id) }, onCopy = { actions.onCopy(row.entry) })
                HorizontalDivider()
            }
        }

        SectionHeader(stringResource(R.string.ui_home_settings))
        SettingNavRow(stringResource(R.string.ui_stt_title), { actions.onNavigate(Routes.STT) })
        SettingNavRow(stringResource(R.string.ui_cleanup_title), { actions.onNavigate(Routes.CLEANUP) })
        SettingNavRow(stringResource(R.string.ui_dict_title), { actions.onNavigate(Routes.DICTIONARY) })
        SettingNavRow(stringResource(R.string.ui_snip_title), { actions.onNavigate(Routes.SNIPPETS) })
        SettingNavRow(stringResource(R.string.ui_hist_title), { actions.onNavigate(Routes.HISTORY) })
        SettingNavRow(stringResource(R.string.ui_prefs_title), { actions.onNavigate(Routes.PREFS) })
        SettingNavRow(stringResource(R.string.ui_privacy_title), { actions.onNavigate(Routes.PRIVACY) })
        SettingNavRow(stringResource(R.string.ui_about_title), { actions.onNavigate(Routes.ABOUT) })
    }
}

@Preview(showBackground = true)
@Composable
private fun HomeScreenPreview() {
    val entry = HistoryEntry(id = 1, ts = 1_700_000_000_000, text = "Ship the release on Friday.", provider = "openai")
    OpenTalkTheme {
        ScreenScaffold(title = stringResource(R.string.app_name), onBack = null) { padding ->
            Column(Modifier.padding(padding).verticalScroll(rememberScrollState())) {
                HomeContent(
                    HomeUiState(
                        status = HomeStatus.READY,
                        bubbleEnabled = true,
                        perms = PermissionState(mic = true, accessibility = true),
                        sttNotConfigured = true,
                        retryAvailable = true,
                        recent = listOf(HistoryRow(entry, "14:05", "OpenAI · 840 ms")),
                        onboardingDone = true,
                    ),
                    HomeActions(),
                )
            }
        }
    }
}
