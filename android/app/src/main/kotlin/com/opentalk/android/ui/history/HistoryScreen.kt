package com.opentalk.android.ui.history

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.opentalk.android.R
import com.opentalk.android.model.HistoryEntry
import com.opentalk.android.model.HistoryStatus
import com.opentalk.android.ui.OpenTalkTheme
import com.opentalk.android.ui.components.BannerTone
import com.opentalk.android.ui.components.ConfirmDialog
import com.opentalk.android.ui.components.NoteText
import com.opentalk.android.ui.components.ScreenScaffold
import com.opentalk.android.ui.components.SettingSwitchRow
import com.opentalk.android.ui.components.StatusBanner
import com.opentalk.android.ui.components.rememberMessageHost
import com.opentalk.android.ui.uiViewModel

class HistoryActions(
    val onQuery: (String) -> Unit = {},
    val onShowDiscarded: (Boolean) -> Unit = {},
    val onOpen: (HistoryEntry) -> Unit = {},
    val onCopy: (HistoryEntry) -> Unit = {},
    val onLoadOlder: () -> Unit = {},
    val onClear: () -> Unit = {},
    val onOpenPrivacy: () -> Unit = {},
)

/** History (route `history`). */
@Composable
fun HistoryScreen(onBack: () -> Unit, onOpenEntry: (Long) -> Unit, onOpenPrivacy: () -> Unit) {
    val vm = uiViewModel { HistoryViewModel(it) }
    val state by vm.state.collectAsStateWithLifecycle()
    val host = rememberMessageHost(vm.messages)
    ScreenScaffold(title = stringResource(R.string.ui_hist_title), onBack = onBack, snackbarHostState = host) { padding ->
        HistoryContent(
            state = state,
            actions = HistoryActions(
                onQuery = vm::setQuery,
                onShowDiscarded = vm::setShowDiscarded,
                onOpen = { onOpenEntry(it.id) },
                onCopy = vm::copy,
                onLoadOlder = vm::loadOlder,
                onClear = vm::clearAll,
                onOpenPrivacy = onOpenPrivacy,
            ),
            padding = padding,
        )
    }
}

@Composable
fun HistoryContent(state: HistoryUiState, actions: HistoryActions, padding: PaddingValues, modifier: Modifier = Modifier) {
    var confirmClear by remember { mutableStateOf(false) }
    LazyColumn(modifier = modifier, contentPadding = padding) {
        item {
            if (!state.historyEnabled) {
                StatusBanner(
                    stringResource(R.string.ui_hist_off_banner),
                    tone = BannerTone.WARNING,
                    actionLabel = stringResource(R.string.ui_hist_open_privacy),
                    onAction = actions.onOpenPrivacy,
                )
            }
            OutlinedTextField(
                value = state.query,
                onValueChange = actions.onQuery,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                label = { Text(stringResource(R.string.ui_hist_search)) },
                singleLine = true,
            )
            SettingSwitchRow(
                title = stringResource(R.string.ui_hist_show_discarded),
                checked = state.showDiscarded,
                onCheckedChange = actions.onShowDiscarded,
            )
            if (state.statsLine.isNotBlank() && state.rows.isNotEmpty()) NoteText(state.statsLine)
            if (state.rows.isEmpty() && !state.loading) {
                NoteText(
                    when {
                        state.query.isNotBlank() -> stringResource(R.string.ui_hist_no_match, state.query.trim().take(40))
                        state.hasAnyEntries && !state.showDiscarded -> stringResource(R.string.ui_hist_only_discarded)
                        state.historyEnabled -> stringResource(R.string.ui_hist_empty)
                        else -> stringResource(R.string.ui_hist_empty_off)
                    },
                )
            }
        }
        items(state.rows, key = { it.entry.id }) { row ->
            HistoryRowItem(row, onOpen = { actions.onOpen(row.entry) }, onCopy = { actions.onCopy(row.entry) })
            HorizontalDivider()
        }
        item {
            if (state.canLoadOlder) {
                OutlinedButton(onClick = actions.onLoadOlder, modifier = Modifier.padding(16.dp)) {
                    Text(stringResource(R.string.ui_hist_load_older))
                }
            }
            if (state.rows.isNotEmpty() || state.hasAnyEntries) {
                TextButton(onClick = { confirmClear = true }, modifier = Modifier.padding(horizontal = 8.dp)) {
                    Text(stringResource(R.string.ui_hist_clear))
                }
            }
        }
    }
    if (confirmClear) {
        ConfirmDialog(
            title = stringResource(R.string.ui_hist_clear_title),
            body = stringResource(R.string.ui_hist_clear_body),
            confirmLabel = stringResource(R.string.ui_clear_all),
            onConfirm = {
                confirmClear = false
                actions.onClear()
            },
            onDismiss = { confirmClear = false },
        )
    }
}

/** A 58 dp list row: when, preview, meta, status chips and a copy button for successful dictations. */
@Composable
fun HistoryRowItem(row: HistoryRow, onOpen: () -> Unit, onCopy: () -> Unit, modifier: Modifier = Modifier) {
    val e = row.entry
    val preview = HistoryLogic.preview(e) ?: stringResource(if (e.status == HistoryStatus.FAILED) R.string.ui_hist_failed_generic else R.string.ui_hist_no_transcript)
    Row(
        modifier.fillMaxWidth().height(ROW_HEIGHT).clickable(onClick = onOpen).padding(start = 16.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(preview, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                listOf(row.whenLabel, row.meta).filter { it.isNotBlank() }.joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        when {
            e.status == HistoryStatus.FAILED -> StatusChip(stringResource(R.string.ui_hist_chip_failed), error = true)
            e.status == HistoryStatus.DISCARDED -> StatusChip(stringResource(R.string.ui_hist_chip_discarded), error = false)
            e.rewritten -> StatusChip(stringResource(R.string.ui_hist_chip_rewritten), error = false)
        }
        if (e.status == HistoryStatus.OK && e.text.isNotBlank()) {
            IconButton(onClick = onCopy) {
                Icon(Icons.Filled.ContentCopy, contentDescription = stringResource(R.string.ui_hist_copy))
            }
        }
    }
}

@Composable
private fun StatusChip(label: String, error: Boolean) {
    AssistChip(
        onClick = {},
        enabled = false,
        label = { Text(label, style = MaterialTheme.typography.labelSmall) },
        colors = AssistChipDefaults.assistChipColors(
            disabledLabelColor = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        ),
    )
}

private val ROW_HEIGHT = 58.dp

@Preview(showBackground = true)
@Composable
private fun HistoryScreenPreview() {
    val ok = HistoryEntry(id = 3, ts = 1_700_000_000_000, text = "Ship the release on Friday.", raw = "ship it", provider = "openai", model = "gpt-4o-mini-transcribe")
    val failed = HistoryEntry(id = 2, ts = 1_699_990_000_000, status = HistoryStatus.FAILED, error = "Groq rejected the key (401).")
    OpenTalkTheme {
        ScreenScaffold(title = stringResource(R.string.ui_hist_title), onBack = {}) { padding ->
            HistoryContent(
                state = HistoryUiState(
                    rows = listOf(
                        HistoryRow(ok, "14:05", "OpenAI · gpt-4o-mini-transcribe · 840 ms"),
                        HistoryRow(failed, "Yesterday 09:05", ""),
                    ),
                    statsLine = "1 dictation · 4 words · 1 failed",
                    loading = false,
                    hasAnyEntries = true,
                    canLoadOlder = true,
                ),
                actions = HistoryActions(),
                padding = padding,
            )
        }
    }
}
