package com.opentalk.android.ui.dictionary

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.opentalk.android.R
import com.opentalk.android.model.Snippet
import com.opentalk.android.ui.OpenTalkTheme
import com.opentalk.android.ui.components.BannerTone
import com.opentalk.android.ui.components.ConfirmDialog
import com.opentalk.android.ui.components.NoteText
import com.opentalk.android.ui.components.ScreenScaffold
import com.opentalk.android.ui.components.SectionHeader
import com.opentalk.android.ui.components.StatusBanner
import com.opentalk.android.ui.components.rememberMessageHost
import com.opentalk.android.ui.uiViewModel

class SnippetsActions(
    val onOpen: (Int) -> Unit = {},
    val onNew: () -> Unit = {},
    val onImport: () -> Unit = {},
    val onExport: () -> Unit = {},
    val onClear: () -> Unit = {},
)

/** Snippets (route `snippets`): say a trigger while dictating to paste its text. */
@Composable
fun SnippetsScreen(
    onBack: () -> Unit,
    onOpen: (Int) -> Unit,
    onNew: () -> Unit,
    viewModel: DictionaryViewModel = uiViewModel { DictionaryViewModel(it) },
) {
    val state by viewModel.snippets.collectAsStateWithLifecycle()
    val host = rememberMessageHost(viewModel.messages)
    ScreenScaffold(title = stringResource(R.string.ui_snip_title), onBack = onBack, snackbarHostState = host) { padding ->
        SnippetsContent(
            state,
            SnippetsActions(onOpen, onNew, viewModel::importFromClipboard, viewModel::exportSnippets, viewModel::clearSnippets),
            padding,
        )
    }
}

@Composable
fun SnippetsContent(state: SnippetsUiState, actions: SnippetsActions, padding: PaddingValues, modifier: Modifier = Modifier) {
    var confirmClear by remember { mutableStateOf(false) }
    LazyColumn(modifier = modifier, contentPadding = padding) {
        item {
            NoteText(stringResource(R.string.ui_snip_intro))
            if (!state.coreAvailable) StatusBanner(stringResource(R.string.ui_core_unavailable), tone = BannerTone.ERROR)
            Button(onClick = actions.onNew, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                Icon(Icons.Filled.Add, contentDescription = null)
                Text(stringResource(R.string.ui_snip_new), modifier = Modifier.padding(start = 8.dp))
            }
            SectionHeader(pluralStringResource(R.plurals.ui_snip_count, state.snippets.size, state.snippets.size))
            if (state.snippets.isEmpty()) NoteText(stringResource(R.string.ui_snip_empty))
        }
        itemsIndexed(state.snippets, key = { index, s -> "$index:${s.trigger}" }) { index, snippet ->
            ListItem(
                modifier = Modifier.clickable { actions.onOpen(index) },
                headlineContent = { Text(snippet.trigger) },
                supportingContent = { Text(snippet.replacement, maxLines = 2) },
            )
        }
        item {
            SectionHeader(stringResource(R.string.ui_import_export))
            Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = actions.onImport) { Text(stringResource(R.string.ui_import_clipboard)) }
                OutlinedButton(onClick = actions.onExport, enabled = state.snippets.isNotEmpty()) { Text(stringResource(R.string.ui_export_json)) }
            }
            TextButton(onClick = { confirmClear = true }, enabled = state.snippets.isNotEmpty(), modifier = Modifier.padding(horizontal = 8.dp)) {
                Text(stringResource(R.string.ui_snip_clear))
            }
        }
    }
    if (confirmClear) {
        ConfirmDialog(
            title = stringResource(R.string.ui_snip_clear_title),
            body = pluralStringResource(R.plurals.ui_snip_clear_body, state.snippets.size, state.snippets.size),
            confirmLabel = stringResource(R.string.ui_snip_clear_confirm),
            onConfirm = {
                confirmClear = false
                actions.onClear()
            },
            onDismiss = { confirmClear = false },
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun SnippetsScreenPreview() {
    OpenTalkTheme {
        ScreenScaffold(title = stringResource(R.string.ui_snip_title), onBack = {}) { padding ->
            SnippetsContent(
                SnippetsUiState(listOf(Snippet("my email", "me@example.com"), Snippet("sig", "Best,\nAlex"))),
                SnippetsActions(),
                padding,
            )
        }
    }
}
