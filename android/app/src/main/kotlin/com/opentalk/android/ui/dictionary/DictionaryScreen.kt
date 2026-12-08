package com.opentalk.android.ui.dictionary

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.opentalk.android.R
import com.opentalk.android.ui.OpenTalkTheme
import com.opentalk.android.ui.components.BannerTone
import com.opentalk.android.ui.components.ConfirmDialog
import com.opentalk.android.ui.components.NoteText
import com.opentalk.android.ui.components.ScreenScaffold
import com.opentalk.android.ui.components.SectionHeader
import com.opentalk.android.ui.components.SettingNavRow
import com.opentalk.android.ui.components.StatusBanner
import com.opentalk.android.ui.components.rememberMessageHost
import com.opentalk.android.ui.uiViewModel

class DictionaryActions(
    val onFilter: (String) -> Unit = {},
    val onSubmit: (String) -> Boolean = { false },
    val onEdit: (Int) -> Unit = {},
    val onCancelEdit: () -> Unit = {},
    val onInputChanged: () -> Unit = {},
    val onDelete: (Int) -> Unit = {},
    val onImport: () -> Unit = {},
    val onExport: () -> Unit = {},
    val onClear: () -> Unit = {},
    val onOpenSnippets: () -> Unit = {},
)

/** Dictionary (route `dictionary`): names and jargon sent as hints with every dictation. */
@Composable
fun DictionaryScreen(onBack: () -> Unit, onOpenSnippets: () -> Unit, viewModel: DictionaryViewModel = uiViewModel { DictionaryViewModel(it) }) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val host = rememberMessageHost(viewModel.messages)
    ScreenScaffold(title = stringResource(R.string.ui_dict_title), onBack = onBack, snackbarHostState = host) { padding ->
        DictionaryContent(
            state = state,
            actions = DictionaryActions(
                onFilter = viewModel::setFilter,
                onSubmit = viewModel::submit,
                onEdit = viewModel::startEditing,
                onCancelEdit = viewModel::cancelEditing,
                onInputChanged = viewModel::clearError,
                onDelete = viewModel::deleteWord,
                onImport = viewModel::importFromClipboard,
                onExport = viewModel::exportWords,
                onClear = viewModel::clearWords,
                onOpenSnippets = onOpenSnippets,
            ),
            padding = padding,
        )
    }
}

@Composable
fun DictionaryContent(state: DictionaryUiState, actions: DictionaryActions, padding: PaddingValues, modifier: Modifier = Modifier) {
    var input by remember { mutableStateOf("") }
    var confirmClear by remember { mutableStateOf(false) }
    val editing = state.editingIndex
    val editedWord = editing?.let { state.words.getOrNull(it) }
    LaunchedEffect(editing) { if (editedWord != null) input = editedWord }

    LazyColumn(modifier = modifier, contentPadding = padding) {
        item {
            NoteText(stringResource(R.string.ui_dict_intro))
            if (!state.coreAvailable) StatusBanner(stringResource(R.string.ui_core_unavailable), tone = BannerTone.ERROR)
            state.budgetWarning?.let { StatusBanner(it, tone = BannerTone.WARNING) }
            OutlinedTextField(
                value = input,
                onValueChange = {
                    input = it
                    actions.onInputChanged()
                },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                label = { Text(stringResource(if (editing != null) R.string.ui_dict_edit_word else R.string.ui_dict_add_words)) },
                placeholder = { Text(stringResource(if (editing != null) R.string.ui_dict_edit_hint else R.string.ui_dict_add_hint)) },
                isError = state.error != null,
                supportingText = state.error?.let {
                    { Text(stringResource(if (it == DictionaryError.ALREADY_MANY) R.string.ui_dict_already_many else R.string.ui_dict_already_one)) }
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { if (actions.onSubmit(input)) input = "" }),
            )
            Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(enabled = input.isNotBlank(), onClick = { if (actions.onSubmit(input)) input = "" }) {
                    Text(stringResource(if (editing != null) R.string.ui_dict_save_word else R.string.ui_dict_add))
                }
                if (editing != null) {
                    TextButton(onClick = {
                        actions.onCancelEdit()
                        input = ""
                    }) { Text(stringResource(R.string.ui_cancel)) }
                }
            }
            if (state.showFilter) {
                OutlinedTextField(
                    value = state.filter,
                    onValueChange = actions.onFilter,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    label = { Text(stringResource(R.string.ui_dict_filter)) },
                    singleLine = true,
                )
            }
            SectionHeader(pluralStringResource(R.plurals.ui_dict_count, state.words.size, state.words.size))
            if (state.words.isEmpty()) NoteText(stringResource(R.string.ui_dict_empty))
            else if (state.visible.isEmpty()) NoteText(stringResource(R.string.ui_dict_no_match))
        }
        items(state.visible, key = { it }) { index ->
            val word = state.words.getOrNull(index) ?: return@items
            ListItem(
                modifier = Modifier.clickable { actions.onEdit(index) },
                headlineContent = { Text(word) },
                trailingContent = {
                    IconButton(onClick = { actions.onDelete(index) }) {
                        Icon(Icons.Filled.Delete, contentDescription = stringResource(R.string.ui_dict_delete_word, word))
                    }
                },
            )
        }
        item {
            SectionHeader(stringResource(R.string.ui_import_export))
            Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = actions.onImport) { Text(stringResource(R.string.ui_import_clipboard)) }
                OutlinedButton(onClick = actions.onExport, enabled = state.words.isNotEmpty()) { Text(stringResource(R.string.ui_export_json)) }
            }
            TextButton(onClick = { confirmClear = true }, enabled = state.words.isNotEmpty(), modifier = Modifier.padding(horizontal = 8.dp)) {
                Text(stringResource(R.string.ui_dict_clear))
            }
            SettingNavRow(
                title = stringResource(R.string.ui_snip_title),
                description = pluralStringResource(R.plurals.ui_snip_count, state.snippetCount, state.snippetCount),
                onClick = actions.onOpenSnippets,
            )
        }
    }

    if (confirmClear) {
        ConfirmDialog(
            title = stringResource(R.string.ui_dict_clear_title),
            body = pluralStringResource(R.plurals.ui_dict_clear_body, state.words.size, state.words.size),
            confirmLabel = stringResource(R.string.ui_clear_all),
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
private fun DictionaryScreenPreview() {
    val words = listOf("OpenTalk", "Kubernetes", "Zoë", "Grafana", "Terraform", "Whisper", "Deepgram", "Corti")
    OpenTalkTheme {
        ScreenScaffold(title = stringResource(R.string.ui_dict_title), onBack = {}) { padding ->
            DictionaryContent(
                state = DictionaryUiState(
                    words = words,
                    visible = words.indices.toList(),
                    showFilter = true,
                    budgetWarning = "Only the first 100 terms are sent to Deepgram.",
                    snippetCount = 2,
                ),
                actions = DictionaryActions(),
                padding = padding,
            )
        }
    }
}
