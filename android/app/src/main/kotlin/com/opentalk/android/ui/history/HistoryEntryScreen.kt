package com.opentalk.android.ui.history

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.opentalk.android.R
import com.opentalk.android.ui.resolve
import com.opentalk.android.model.HistoryEntry
import com.opentalk.android.model.HistoryStatus
import com.opentalk.android.ui.OpenTalkTheme
import com.opentalk.android.ui.components.BannerTone
import com.opentalk.android.ui.components.ConfirmDialog
import com.opentalk.android.ui.components.NoteText
import com.opentalk.android.ui.components.ScreenScaffold
import com.opentalk.android.ui.components.SectionHeader
import com.opentalk.android.ui.components.StatusBanner
import com.opentalk.android.ui.components.rememberMessageHost
import com.opentalk.android.ui.uiViewModel

class HistoryEntryActions(
    val onCopyText: () -> Unit = {},
    val onCopyRaw: () -> Unit = {},
    val onCopyOriginal: () -> Unit = {},
    val onReinsert: () -> Unit = {},
    val onRetry: () -> Unit = {},
    val onDelete: () -> Unit = {},
)

/** One dictation (route `history/{id}`). */
@Composable
fun HistoryEntryScreen(entryId: Long, onBack: () -> Unit) {
    val vm = uiViewModel(key = "history-entry-$entryId") { HistoryEntryViewModel(it, entryId) }
    val state by vm.state.collectAsStateWithLifecycle()
    val host = rememberMessageHost(vm.messages)
    val context = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(vm) {
        vm.finished.collect { message ->
            android.widget.Toast.makeText(context, message.resolve(context), android.widget.Toast.LENGTH_SHORT).show()
            onBack()
        }
    }
    ScreenScaffold(title = stringResource(R.string.ui_hist_entry_title), onBack = onBack, snackbarHostState = host) { padding ->
        Column(Modifier.padding(padding).verticalScroll(rememberScrollState())) {
            HistoryEntryContent(
                state,
                HistoryEntryActions(vm::copyText, vm::copyRaw, vm::copyOriginal, vm::reinsert, vm::retry, vm::delete),
            )
        }
    }
}

@Composable
fun HistoryEntryContent(state: HistoryEntryUiState, actions: HistoryEntryActions, modifier: Modifier = Modifier) {
    var confirmDelete by remember { mutableStateOf(false) }
    val entry = state.entry
    Column(modifier) {
        if (entry == null) {
            if (state.loaded) NoteText(stringResource(R.string.ui_hist_entry_gone))
            return@Column
        }
        when (entry.status) {
            HistoryStatus.FAILED -> StatusBanner(
                entry.error?.trim().takeUnless { it.isNullOrEmpty() } ?: stringResource(R.string.ui_hist_failed_generic),
                tone = BannerTone.ERROR,
            )
            HistoryStatus.DISCARDED -> StatusBanner(stringResource(R.string.ui_hist_discarded_banner), tone = BannerTone.WARNING)
            HistoryStatus.OK -> Unit
        }
        if (entry.rewritten) StatusBanner(stringResource(R.string.ui_hist_rewritten_banner))
        else if (entry.aiCleaned) StatusBanner(stringResource(R.string.ui_hist_cleaned_banner))
        else if (entry.cleanupFailed) StatusBanner(stringResource(R.string.ui_hist_cleanup_failed_banner), tone = BannerTone.WARNING)

        Text(
            listOf(state.whenFull, entry.appName.orEmpty(), state.meta).filter { it.isNotBlank() }.joinToString(" · "),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )

        state.retry?.let { action ->
            Button(onClick = actions.onRetry, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                Text(stringResource(if (action == RetryAction.RECOVER) R.string.ui_hist_recover else R.string.ui_hist_retry))
            }
        }

        if (entry.text.isNotBlank()) {
            TextBlock(stringResource(R.string.ui_hist_text), entry.text, stringResource(R.string.ui_hist_copy_text), actions.onCopyText)
            Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = actions.onReinsert) { Text(stringResource(R.string.ui_hist_reinsert)) }
            }
        }
        val original = entry.original
        if (!original.isNullOrBlank()) {
            TextBlock(stringResource(R.string.ui_hist_original), original, stringResource(R.string.ui_hist_copy_original), actions.onCopyOriginal)
        }
        if (entry.raw.isNotBlank()) {
            TextBlock(stringResource(R.string.ui_hist_raw), entry.raw, stringResource(R.string.ui_hist_copy_raw), actions.onCopyRaw)
        } else if (entry.text.isBlank()) {
            NoteText(stringResource(R.string.ui_hist_no_transcript))
        }

        Row(Modifier.padding(horizontal = 8.dp, vertical = 16.dp)) {
            OutlinedButton(onClick = { confirmDelete = true }, modifier = Modifier.padding(horizontal = 8.dp)) {
                Icon(Icons.Filled.Delete, contentDescription = null)
                Text(stringResource(R.string.ui_hist_delete), modifier = Modifier.padding(start = 8.dp))
            }
        }
    }
    if (confirmDelete) {
        ConfirmDialog(
            title = stringResource(R.string.ui_hist_delete_title),
            body = stringResource(R.string.ui_hist_delete_body),
            confirmLabel = stringResource(R.string.ui_hist_delete),
            onConfirm = {
                confirmDelete = false
                actions.onDelete()
            },
            onDismiss = { confirmDelete = false },
        )
    }
}

@Composable
private fun TextBlock(title: String, body: String, copyLabel: String, onCopy: () -> Unit) {
    SectionHeader(title)
    Row(Modifier.padding(start = 16.dp), verticalAlignment = Alignment.Top) {
        Text(body, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Normal, modifier = Modifier.weight(1f).padding(top = 8.dp))
        IconButton(onClick = onCopy) { Icon(Icons.Filled.ContentCopy, contentDescription = copyLabel) }
    }
}

@Preview(showBackground = true)
@Composable
private fun HistoryEntryFailedPreview() {
    val entry = HistoryEntry(id = 4, ts = 1_700_000_000_000, status = HistoryStatus.FAILED, error = "Groq rejected the key (401).", appName = "Slack")
    OpenTalkTheme {
        ScreenScaffold(title = stringResource(R.string.ui_hist_entry_title), onBack = {}) { padding ->
            Column(Modifier.padding(padding)) {
                HistoryEntryContent(
                    HistoryEntryUiState(loaded = true, entry = entry, whenFull = "Oct 9, 2026, 14:05", retry = RetryAction.RETRY),
                    HistoryEntryActions(),
                )
            }
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun HistoryEntryOkPreview() {
    val entry = HistoryEntry(
        id = 5, ts = 1_700_000_000_000, text = "Ship it on Friday.", raw = "uh ship it on friday", aiCleaned = true,
        original = null, appName = "Outlook",
    )
    OpenTalkTheme {
        ScreenScaffold(title = stringResource(R.string.ui_hist_entry_title), onBack = {}) { padding ->
            Column(Modifier.padding(padding).verticalScroll(rememberScrollState())) {
                HistoryEntryContent(
                    HistoryEntryUiState(loaded = true, entry = entry, whenFull = "Oct 9, 2026, 14:05", meta = "OpenAI · whisper-1 · 840 ms"),
                    HistoryEntryActions(),
                )
            }
        }
    }
}
