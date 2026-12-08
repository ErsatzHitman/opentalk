package com.opentalk.android.ui.dictionary

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import com.opentalk.android.ui.OpenTalkTheme
import com.opentalk.android.ui.components.ConfirmDialog
import com.opentalk.android.ui.components.NoteText
import com.opentalk.android.ui.components.ScreenScaffold
import com.opentalk.android.ui.uiViewModel

/** Everything the editor draws; [clash] is the live result of `dictTriggerTaken`. */
data class SnippetEditorState(val isNew: Boolean, val clash: Boolean)

/**
 * Snippet editor (route `snippet/{index}`); [index] -1 creates a new snippet. Trigger and replacement are plain
 * text (not secrets), kept in `rememberSaveable` so a rotation does not lose the draft.
 */
@Composable
fun SnippetEditorScreen(index: Int, onBack: () -> Unit, viewModel: DictionaryViewModel = uiViewModel { DictionaryViewModel(it) }) {
    val snippets by viewModel.snippets.collectAsStateWithLifecycle()
    val existing = snippets.snippets.getOrNull(index)
    val isNew = existing == null
    var trigger by androidx.compose.runtime.saveable.rememberSaveable(index) { mutableStateOf(existing?.trigger.orEmpty()) }
    var replacement by androidx.compose.runtime.saveable.rememberSaveable(index) { mutableStateOf(existing?.replacement.orEmpty()) }
    var confirmDelete by remember { mutableStateOf(false) }
    val target = if (isNew) null else index
    val context = androidx.compose.ui.platform.LocalContext.current
    // This screen has no snackbar host and is popped right after the action: confirm with a system toast on the page it returns to.
    val savedText = stringResource(R.string.ui_snip_saved)
    val deletedText = stringResource(R.string.ui_snip_deleted)
    fun toast(text: String) = android.widget.Toast.makeText(context, text, android.widget.Toast.LENGTH_SHORT).show()
    val clash = viewModel.triggerClash(target, trigger)

    ScreenScaffold(
        title = stringResource(if (isNew) R.string.ui_snip_new else R.string.ui_snip_edit),
        onBack = onBack,
    ) { padding ->
        Column(Modifier.padding(padding).verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SnippetEditorFields(
                trigger = trigger,
                replacement = replacement,
                state = SnippetEditorState(isNew, clash),
                onTrigger = { trigger = it },
                onReplacement = { replacement = it },
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    enabled = trigger.isNotBlank() && replacement.isNotEmpty() && !clash,
                    onClick = {
                        if (viewModel.saveSnippet(target, trigger, replacement)) {
                            toast(savedText)
                            onBack()
                        }
                    },
                ) { Text(stringResource(R.string.ui_snip_save)) }
                if (!isNew) {
                    TextButton(onClick = { confirmDelete = true }) { Text(stringResource(R.string.ui_snip_delete)) }
                }
            }
        }
    }
    if (confirmDelete) {
        ConfirmDialog(
            title = stringResource(R.string.ui_snip_delete_title),
            body = stringResource(R.string.ui_snip_delete_body),
            confirmLabel = stringResource(R.string.ui_snip_delete),
            onConfirm = {
                confirmDelete = false
                viewModel.deleteSnippet(index)
                toast(deletedText)
                onBack()
            },
            onDismiss = { confirmDelete = false },
        )
    }
}

@Composable
fun SnippetEditorFields(
    trigger: String,
    replacement: String,
    state: SnippetEditorState,
    onTrigger: (String) -> Unit,
    onReplacement: (String) -> Unit,
) {
    OutlinedTextField(
        value = trigger,
        onValueChange = onTrigger,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(stringResource(R.string.ui_snip_trigger)) },
        placeholder = { Text(stringResource(R.string.ui_snip_trigger_hint)) },
        singleLine = true,
        isError = state.clash,
        supportingText = if (state.clash) {
            { Text(stringResource(R.string.ui_snip_clash)) }
        } else {
            null
        },
    )
    OutlinedTextField(
        value = replacement,
        onValueChange = onReplacement,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(stringResource(R.string.ui_snip_replacement)) },
        placeholder = { Text(stringResource(R.string.ui_snip_replacement_hint)) },
        minLines = 3,
    )
    NoteText(stringResource(R.string.ui_snip_match_note))
}

@Preview(showBackground = true)
@Composable
private fun SnippetEditorPreview() {
    OpenTalkTheme {
        ScreenScaffold(title = stringResource(R.string.ui_snip_edit), onBack = {}) { padding ->
            Column(Modifier.padding(padding).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SnippetEditorFields("my email", "me@example.com", SnippetEditorState(isNew = false, clash = true), {}, {})
            }
        }
    }
}
