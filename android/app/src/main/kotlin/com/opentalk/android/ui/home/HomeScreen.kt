package com.opentalk.android.ui.home

import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.automirrored.filled.ShortText
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.BubbleChart
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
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
import com.opentalk.android.ui.components.SettingsGroup
import com.opentalk.android.ui.components.StatusBanner
import com.opentalk.android.ui.components.rememberMessageHost
import com.opentalk.android.ui.history.HistoryRow
import com.opentalk.android.ui.history.HistoryRowItem
import com.opentalk.android.ui.onboarding.PermissionIntents
import com.opentalk.android.ui.onboarding.PermissionState
import com.opentalk.android.ui.uiViewModel
import com.opentalk.android.util.Routes

class HomeActions(
    val onToggleBubble: (Boolean) -> Unit = {},
    val onRetry: () -> Unit = {},
    val onNavigate: (String) -> Unit = {},
    val onOpenEntry: (Long) -> Unit = {},
    val onCopy: (HistoryEntry) -> Unit = {},
    val onKeyboard: () -> Unit = {},
)

/** Home (route `home`). [onNavigate] receives a `Routes` constant. */
@Composable
fun HomeScreen(onNavigate: (String) -> Unit, onOpenEntry: (Long) -> Unit) {
    val vm = uiViewModel { HomeViewModel(it) }
    val state by vm.state.collectAsStateWithLifecycle()
    val host = rememberMessageHost(vm.messages)
    val context = LocalContext.current
    val needsSetup = stringResource(R.string.ui_home_needs_setup)
    val bubblesOff = stringResource(R.string.ui_home_bubbles_off)
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { vm.refresh() }
    ScreenScaffold(title = stringResource(R.string.app_name), onBack = null, snackbarHostState = host) { padding ->
        Column(Modifier.padding(padding).verticalScroll(rememberScrollState())) {
            HomeContent(
                state = state,
                actions = HomeActions(
                    onToggleBubble = { on ->
                        when (vm.setBubbleEnabled(on)) {
                            BubbleToggle.NEEDS_SETUP -> {
                                // a snackbar would die with this screen: the setup opens right now, so tell the user with a toast
                                android.widget.Toast.makeText(context, needsSetup, android.widget.Toast.LENGTH_LONG).show()
                                onNavigate(Routes.ONBOARDING)
                            }
                            BubbleToggle.NEEDS_BUBBLE_SETTINGS -> {
                                android.widget.Toast.makeText(context, bubblesOff, android.widget.Toast.LENGTH_LONG).show()
                                try {
                                    context.startActivity(vm.bubbleSettingsIntent())
                                } catch (e: android.content.ActivityNotFoundException) {
                                    onNavigate(Routes.ONBOARDING)
                                }
                            }
                            else -> Unit
                        }
                    },
                    onRetry = vm::retryLast,
                    onNavigate = onNavigate,
                    onOpenEntry = onOpenEntry,
                    onCopy = vm::copy,
                    onKeyboard = {
                        if (state.perms.keyboard) {
                            context.getSystemService(InputMethodManager::class.java)?.showInputMethodPicker()
                        } else {
                            try {
                                context.startActivity(PermissionIntents.keyboardSettings())
                            } catch (e: android.content.ActivityNotFoundException) {
                                onNavigate(Routes.ONBOARDING)
                            }
                        }
                    },
                ),
            )
        }
    }
}

@Composable
fun HomeContent(state: HomeUiState, actions: HomeActions, modifier: Modifier = Modifier) {
    Column(modifier.padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        BubbleCard(state, actions)

        if (state.permissionsLost) {
            StatusBanner(
                stringResource(R.string.ui_home_permissions_lost),
                tone = BannerTone.ERROR,
                actionLabel = stringResource(R.string.ui_home_open_setup),
                onAction = { actions.onNavigate(Routes.ONBOARDING) },
            )
        }
        if (state.sttNotConfigured) {
            StatusBanner(
                stringResource(R.string.ui_home_stt_banner),
                tone = BannerTone.WARNING,
                actionLabel = stringResource(R.string.ui_home_stt_banner_action),
                onAction = { actions.onNavigate(Routes.STT) },
            )
        }
        if (state.retryAvailable) RetryCard(actions.onRetry)

        SettingsGroup {
            QuickRow(
                icon = Icons.Filled.Keyboard,
                title = stringResource(R.string.ui_home_keyboard),
                value = stringResource(if (state.perms.keyboard) R.string.ui_home_keyboard_on else R.string.ui_home_keyboard_off),
                onClick = actions.onKeyboard,
            )
            if (!state.onboardingDone || !state.perms.canDictate) {
                HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.surface)
                QuickRow(
                    icon = Icons.Filled.Tune,
                    title = stringResource(R.string.ui_home_setup_guide),
                    value = stringResource(R.string.ui_home_setup_guide_todo),
                    onClick = { actions.onNavigate(Routes.ONBOARDING) },
                )
            }
        }

        if (state.recent.isNotEmpty()) {
            Column {
                SectionHeader(stringResource(R.string.ui_home_recent), grouped = true)
                SettingsGroup {
                    state.recent.forEachIndexed { i, row ->
                        if (i > 0) HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.surface)
                        HistoryRowItem(row, onOpen = { actions.onOpenEntry(row.entry.id) }, onCopy = { actions.onCopy(row.entry) })
                    }
                }
            }
        }

        Column {
            SectionHeader(stringResource(R.string.ui_home_settings), grouped = true)
            SettingsGroup {
                SettingNavRow(stringResource(R.string.ui_stt_title), { actions.onNavigate(Routes.STT) }, icon = Icons.Filled.Mic)
                SettingNavRow(stringResource(R.string.ui_cleanup_title), { actions.onNavigate(Routes.CLEANUP) }, icon = Icons.Filled.AutoAwesome)
                SettingNavRow(stringResource(R.string.ui_dict_title), { actions.onNavigate(Routes.DICTIONARY) }, icon = Icons.AutoMirrored.Filled.MenuBook)
                SettingNavRow(stringResource(R.string.ui_snip_title), { actions.onNavigate(Routes.SNIPPETS) }, icon = Icons.AutoMirrored.Filled.ShortText)
                SettingNavRow(stringResource(R.string.ui_hist_title), { actions.onNavigate(Routes.HISTORY) }, icon = Icons.Filled.History)
            }
            Spacer(Modifier.height(12.dp))
            SettingsGroup {
                SettingNavRow(stringResource(R.string.ui_prefs_title), { actions.onNavigate(Routes.PREFS) }, icon = Icons.Filled.Tune)
                SettingNavRow(stringResource(R.string.ui_privacy_title), { actions.onNavigate(Routes.PRIVACY) }, icon = Icons.Filled.Lock)
                SettingNavRow(stringResource(R.string.ui_about_title), { actions.onNavigate(Routes.ABOUT) }, icon = Icons.Filled.Info)
            }
        }
    }
}

/** The main control: the bubble switch on a large tonal card, with what it is doing right now. */
@Composable
private fun BubbleCard(state: HomeUiState, actions: HomeActions) {
    val on = state.bubbleEnabled
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)
            .toggleable(value = on, role = Role.Switch, onValueChange = actions.onToggleBubble),
        shape = MaterialTheme.shapes.extraLarge,
        color = if (on) colors.primaryContainer else colors.surfaceContainerHigh,
        contentColor = if (on) colors.onPrimaryContainer else colors.onSurface,
    ) {
        Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(Modifier.size(48.dp), shape = CircleShape, color = if (on) colors.primary else colors.secondaryContainer) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            Icons.Filled.BubbleChart,
                            contentDescription = null,
                            tint = if (on) colors.onPrimary else colors.onSecondaryContainer,
                        )
                    }
                }
                Spacer(Modifier.size(16.dp))
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.ui_home_bubble), style = MaterialTheme.typography.titleLarge)
                    Text(
                        stringResource(if (on) state.status.label else R.string.ui_home_bubble_off),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                Switch(checked = on, onCheckedChange = null)
            }
            Text(
                stringResource(
                    when {
                        state.systemBubble -> R.string.ui_home_bubble_desc_system
                        state.perms.canEnableBubble || state.perms.systemBubbleSupported -> R.string.ui_home_bubble_desc
                        else -> R.string.ui_home_bubble_desc_setup
                    },
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = if (on) colors.onPrimaryContainer.copy(alpha = 0.8f) else colors.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun RetryCard(onRetry: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
    ) {
        Row(Modifier.padding(horizontal = 20.dp, vertical = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.ui_home_retry_title), style = MaterialTheme.typography.titleMedium)
                Text(stringResource(R.string.ui_home_retry_desc), style = MaterialTheme.typography.bodyMedium)
            }
            Button(onClick = onRetry) {
                Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.size(8.dp))
                Text(stringResource(R.string.ui_home_retry))
            }
        }
    }
}

@Composable
private fun QuickRow(icon: ImageVector, title: String, value: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        com.opentalk.android.ui.components.RowIcon(icon)
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(value, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        FilledTonalButton(onClick = onClick) { Text(stringResource(R.string.ui_home_open)) }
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
