package com.opentalk.android.ui.stt

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.opentalk.android.R
import com.opentalk.android.ui.OpenTalkTheme
import com.opentalk.android.ui.components.BannerTone
import com.opentalk.android.ui.components.ChoiceOption
import com.opentalk.android.ui.components.ChoiceSheet
import com.opentalk.android.ui.components.ConfigTextField
import com.opentalk.android.ui.components.KeyFieldState
import com.opentalk.android.ui.components.NoteText
import com.opentalk.android.ui.components.RadioGroup
import com.opentalk.android.ui.components.ScreenScaffold
import com.opentalk.android.ui.components.SecretField
import com.opentalk.android.ui.components.SectionHeader
import com.opentalk.android.ui.components.rememberMessageHost
import com.opentalk.android.ui.components.SettingValueRow
import com.opentalk.android.ui.components.StatusBanner
import com.opentalk.android.ui.prefs.Languages
import com.opentalk.android.ui.uiViewModel

/** The user actions of the STT content, as lambdas so previews can pass no-ops. */
class SttActions(
    val onEngine: (String) -> Unit = {},
    val onProvider: (String) -> Unit = {},
    val onModel: (String) -> Unit = {},
    val onSaveKey: (secretName: String, value: String) -> Unit = { _, _ -> },
    val onRemoveKey: (String) -> Unit = {},
    val onCustomBaseUrl: (String) -> Unit = {},
    val onCustomModel: (String) -> Unit = {},
    val onCortiEnvironment: (String) -> Unit = {},
    val onCortiTenant: (String) -> Unit = {},
    val onLanguage: (String) -> Unit = {},
    val onTest: () -> Unit = {},
)

private fun SttViewModel.actions() = SttActions(
    onEngine = this::setEngine,
    onProvider = this::setProvider,
    onModel = this::setModel,
    onSaveKey = this::saveKey,
    onRemoveKey = this::removeKey,
    onCustomBaseUrl = this::setCustomBaseUrl,
    onCustomModel = this::setCustomModel,
    onCortiEnvironment = this::setCortiEnvironment,
    onCortiTenant = this::setCortiTenant,
    onLanguage = this::setLanguage,
    onTest = this::runTest,
)

/** Speech-to-text settings (route `stt`). */
@Composable
fun SttScreen(onBack: () -> Unit) {
    val vm = uiViewModel { SttViewModel(it) }
    val state by vm.state.collectAsStateWithLifecycle()
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { vm.refresh() }
    val host = rememberMessageHost(vm.messages)
    ScreenScaffold(title = stringResource(R.string.ui_stt_title), onBack = onBack, snackbarHostState = host) { padding ->
        Column(Modifier.padding(padding).verticalScroll(rememberScrollState())) {
            SttContent(state, vm.actions(), compact = false)
        }
    }
}

/**
 * The speech-to-text controls. [compact] (used by the onboarding step) leaves out the model radios and the
 * language row, which are tuning rather than setup.
 */
@Composable
fun SttContent(state: SttUiState, actions: SttActions, compact: Boolean, modifier: Modifier = Modifier) {
    var providerSheet by remember { mutableStateOf(false) }
    var languageSheet by remember { mutableStateOf(false) }
    if (state.loading) return // the real state is a few milliseconds away (built off the main thread)
    Column(modifier) {
        SectionHeader(stringResource(R.string.ui_stt_engine))
        Column(Modifier.selectableGroup()) {
            EngineRow(
                title = stringResource(R.string.ui_stt_engine_cloud),
                description = stringResource(R.string.ui_stt_engine_cloud_desc),
                selected = state.engine == "cloud",
                enabled = true,
            ) { actions.onEngine("cloud") }
            EngineRow(
                title = stringResource(R.string.ui_stt_engine_local),
                description = stringResource(if (state.onDeviceAvailable) R.string.ui_stt_engine_local_desc else R.string.ui_stt_engine_local_unavailable),
                selected = state.engine == "local",
                enabled = state.onDeviceAvailable || state.engine == "local",
            ) { actions.onEngine("local") }
        }

        if (state.engine == "local") {
            if (state.onDeviceMayUseNetwork) {
                StatusBanner(stringResource(R.string.ui_stt_local_live_warning), tone = BannerTone.WARNING)
            }
            NoteText(stringResource(R.string.ui_stt_local_note))
        } else {
            if (!state.coreAvailable) {
                StatusBanner(stringResource(R.string.ui_core_unavailable), tone = BannerTone.ERROR)
            }
            if (state.providerHidden) {
                StatusBanner(stringResource(R.string.ui_stt_provider_hidden), tone = BannerTone.WARNING)
            }
            SectionHeader(stringResource(R.string.ui_stt_provider_section))
            SettingValueRow(
                title = stringResource(R.string.ui_stt_provider),
                value = state.providerName.ifBlank { stringResource(R.string.ui_stt_provider_none) },
                onClick = { providerSheet = true },
            )
            if (!compact && state.models.isNotEmpty()) {
                SectionHeader(stringResource(R.string.ui_stt_model))
                RadioGroup(state.models, state.modelId, actions.onModel)
            }
            if (state.isCustom) {
                SectionHeader(stringResource(R.string.ui_stt_custom_section))
                NoteText(stringResource(R.string.ui_stt_custom_note))
                ConfigTextField(
                    label = stringResource(R.string.ui_stt_custom_url),
                    value = state.customBaseUrl,
                    onValueChange = actions.onCustomBaseUrl,
                    placeholder = stringResource(R.string.ui_stt_custom_url_hint),
                    keyboardType = androidx.compose.ui.text.input.KeyboardType.Uri,
                    normalize = String::trim,
                )
                ConfigTextField(
                    label = stringResource(R.string.ui_stt_custom_model),
                    value = state.customModel,
                    onValueChange = actions.onCustomModel,
                    normalize = String::trim,
                )
            }
            if (state.isCorti) {
                SectionHeader(stringResource(R.string.ui_stt_corti_section))
                // only "us" and "eu" exist: anything else makes the provider reject every request
                Text(stringResource(R.string.ui_stt_corti_environment), style = MaterialTheme.typography.labelLarge)
                RadioGroup(
                    listOf(ChoiceOption("us", stringResource(R.string.ui_stt_corti_environment_us)), ChoiceOption("eu", stringResource(R.string.ui_stt_corti_environment_eu))),
                    state.cortiEnvironment.trim().lowercase(),
                    actions.onCortiEnvironment,
                )
                ConfigTextField(
                    label = stringResource(R.string.ui_stt_corti_tenant),
                    value = state.cortiTenant,
                    onValueChange = actions.onCortiTenant,
                    normalize = String::trim,
                )
            }
            if (state.keyFields.isNotEmpty()) {
                SectionHeader(stringResource(R.string.ui_stt_key_section))
                state.keyFields.forEach { field ->
                    SecretField(
                        state = field,
                        onSave = { actions.onSaveKey(field.secretName, it) },
                        onRemove = { actions.onRemoveKey(field.secretName) },
                    )
                }
            }
        }

        if (!compact) {
            SectionHeader(stringResource(R.string.ui_stt_language_section))
            SettingValueRow(
                title = stringResource(R.string.ui_stt_language),
                value = Languages.labelOf(state.language),
                description = stringResource(R.string.ui_stt_language_note),
                onClick = { languageSheet = true },
            )
        }

        SectionHeader(stringResource(R.string.ui_stt_test_section))
        TestRow(state, actions.onTest)
    }

    if (providerSheet) {
        ChoiceSheet(
            title = stringResource(R.string.ui_stt_provider),
            options = state.providers.map { ChoiceOption(it.id, it.name, recommended = it.recommended) },
            selectedId = state.providerId,
            onSelect = {
                actions.onProvider(it)
                providerSheet = false
            },
            onDismiss = { providerSheet = false },
        )
    }
    if (languageSheet) {
        ChoiceSheet(
            title = stringResource(R.string.ui_stt_language),
            options = Languages.all.map { ChoiceOption(it.code, it.label) },
            selectedId = state.language,
            onSelect = {
                actions.onLanguage(it)
                languageSheet = false
            },
            onDismiss = { languageSheet = false },
        )
    }
}

@Composable
private fun EngineRow(title: String, description: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    ListItem(
        modifier = Modifier.selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick),
        headlineContent = { Text(title) },
        supportingContent = { Text(description) },
        leadingContent = { RadioButton(selected = selected, onClick = null, enabled = enabled) },
    )
}

@Composable
private fun TestRow(state: SttUiState, onTest: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Button(onClick = onTest, enabled = state.testHint.ready && state.test != TestState.Running) {
                Text(stringResource(R.string.ui_stt_test))
            }
            if (state.test == TestState.Running) CircularProgressIndicator(Modifier.padding(4.dp))
        }
        Text(
            stringResource(state.testHint.res),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val done = (state.test as? TestState.Done)?.outcome
        when (done) {
            is SttTestOutcome.Ok -> {
                Text(stringResource(R.string.ui_stt_test_ok, done.latencyMs), style = MaterialTheme.typography.labelLarge)
                Text(done.text, style = MaterialTheme.typography.bodyMedium)
            }
            is SttTestOutcome.Err -> Text(
                done.message ?: stringResource(R.string.ui_stt_test_failed),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
            null -> Unit
        }
    }
}

private fun previewState() = SttUiState(
    engine = "cloud",
    onDeviceAvailable = true,
    providers = listOf(ProviderOption("openai", "OpenAI", true), ProviderOption("groq", "Groq", false)),
    providerId = "openai",
    providerName = "OpenAI",
    models = listOf(
        ChoiceOption("gpt-4o-mini-transcribe", "GPT-4o mini Transcribe", "Fast", recommended = true),
        ChoiceOption("whisper-1", "Whisper", "Classic"),
    ),
    modelId = "gpt-4o-mini-transcribe",
    keyFields = listOf(KeyFieldState("openai", R.string.ui_stt_key, stored = true, masked = "sk-...abcd")),
    configured = true,
    testHint = TestHint.READY,
    test = TestState.Done(SttTestOutcome.Ok("Hey, can you send the quarterly report?", 840)),
)

@Preview(showBackground = true)
@Composable
private fun SttScreenPreview() {
    OpenTalkTheme {
        ScreenScaffold(title = stringResource(R.string.ui_stt_title), onBack = {}) { padding ->
            Column(Modifier.padding(padding).verticalScroll(rememberScrollState())) {
                SttContent(previewState(), SttActions(), compact = false)
            }
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun SttContentCompactPreview() {
    OpenTalkTheme {
        Column(Modifier.padding(PaddingValues(8.dp))) {
            SttContent(previewState().copy(keyFields = emptyList(), test = TestState.Idle, testHint = TestHint.SAVE_KEY), SttActions(), compact = true)
        }
    }
}
