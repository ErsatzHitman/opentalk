package com.opentalk.android.ui.components

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.opentalk.android.R

/**
 * What a [SecretField] needs to draw. It deliberately holds only [masked], the display form from
 * `SecretStore.mask` ("sk-...abcd"), never the key itself.
 */
data class KeyFieldState(
    /** The `SecretStore` name this field edits. */
    val secretName: String,
    @StringRes val labelRes: Int,
    val stored: Boolean,
    val masked: String? = null,
    val keyUrl: String? = null,
    @StringRes val hintRes: Int? = null,
)

/**
 * Key entry in three states: unset (field + Save), stored (masked + Replace / Remove) and replacing (field +
 * Save / Cancel). The typed text lives in plain `remember`, NOT `rememberSaveable`: it must never reach the saved
 * instance state, and it is dropped after saving.
 */
@Composable
fun SecretField(
    state: KeyFieldState,
    onSave: (String) -> Unit,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var replacing by remember(state.secretName) { mutableStateOf(false) }
    var text by remember(state.secretName) { mutableStateOf("") }
    var visible by remember(state.secretName) { mutableStateOf(false) }
    val uriHandler = LocalUriHandler.current
    val editing = !state.stored || replacing

    Column(modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!editing) {
            Text(stringResource(state.labelRes), style = MaterialTheme.typography.labelLarge)
            Text(
                stringResource(R.string.ui_key_stored, state.masked.orEmpty()),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { replacing = true }) { Text(stringResource(R.string.ui_key_replace)) }
                TextButton(onClick = onRemove) { Text(stringResource(R.string.ui_key_remove)) }
            }
        } else {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(state.labelRes)) },
                placeholder = state.hintRes?.let { { Text(stringResource(it)) } },
                singleLine = true,
                visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                trailingIcon = {
                    IconButton(onClick = { visible = !visible }) {
                        Icon(
                            if (visible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                            contentDescription = stringResource(if (visible) R.string.ui_key_hide else R.string.ui_key_show),
                        )
                    }
                },
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    enabled = text.isNotBlank(),
                    onClick = {
                        onSave(text)
                        text = ""
                        visible = false
                        replacing = false
                    },
                ) { Text(stringResource(R.string.ui_key_save)) }
                if (state.stored) {
                    TextButton(onClick = { text = ""; replacing = false }) { Text(stringResource(R.string.ui_cancel)) }
                }
                val url = state.keyUrl
                if (!url.isNullOrBlank()) {
                    TextButton(onClick = { uriHandler.openUri(url) }) { Text(stringResource(R.string.ui_key_get)) }
                }
            }
        }
    }
}
