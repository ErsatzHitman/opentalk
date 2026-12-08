package com.opentalk.android.ui.prefs

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ListItem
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
import com.opentalk.android.R
import com.opentalk.android.ui.OpenTalkTheme
import com.opentalk.android.ui.components.ConfirmDialog
import com.opentalk.android.ui.components.NoteText
import com.opentalk.android.ui.components.ScreenScaffold
import com.opentalk.android.ui.components.SectionHeader
import com.opentalk.android.ui.components.rememberMessageHost
import com.opentalk.android.ui.uiViewModel

/** About (route `about`): version, the accessibility disclosure and "Reset app data". */
@Composable
fun AboutScreen(onBack: () -> Unit) {
    val vm = uiViewModel { PrefsViewModel(it) }
    val host = rememberMessageHost(vm.messages)
    ScreenScaffold(title = stringResource(R.string.ui_about_title), onBack = onBack, snackbarHostState = host) { padding ->
        Column(Modifier.padding(padding).verticalScroll(rememberScrollState())) {
            AboutContent(versionName = vm.versionName, onReset = vm::resetAppData)
        }
    }
}

@Composable
fun AboutContent(versionName: String, onReset: () -> Unit, modifier: Modifier = Modifier) {
    var confirmReset by remember { mutableStateOf(false) }
    Column(modifier) {
        SectionHeader(stringResource(R.string.app_name))
        ListItem(
            headlineContent = { Text(stringResource(R.string.ui_about_version)) },
            trailingContent = { Text(stringResource(R.string.ui_about_version_value, versionName)) },
        )
        NoteText(stringResource(R.string.ui_about_tagline))

        SectionHeader(stringResource(R.string.ui_about_access_section))
        NoteText(stringResource(R.string.a11y_service_description))
        NoteText(stringResource(R.string.ui_about_access_more))

        SectionHeader(stringResource(R.string.ui_about_data_section))
        NoteText(stringResource(R.string.ui_about_data_note))
        NoteText(stringResource(R.string.ui_about_logs_note))
        OutlinedButton(onClick = { confirmReset = true }, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            Text(stringResource(R.string.ui_about_reset))
        }
    }
    if (confirmReset) {
        ConfirmDialog(
            title = stringResource(R.string.ui_about_reset_title),
            body = stringResource(R.string.ui_about_reset_body),
            confirmLabel = stringResource(R.string.ui_about_reset_confirm),
            onConfirm = {
                confirmReset = false
                onReset()
            },
            onDismiss = { confirmReset = false },
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun AboutScreenPreview() {
    OpenTalkTheme {
        ScreenScaffold(title = stringResource(R.string.ui_about_title), onBack = {}) { padding ->
            Column(Modifier.padding(padding).verticalScroll(rememberScrollState())) {
                AboutContent("0.1.0", onReset = {})
            }
        }
    }
}
