package com.opentalk.android.ui.cleanup

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.opentalk.android.R
import com.opentalk.android.model.LlmError
import com.opentalk.android.ui.OpenTalkTheme
import com.opentalk.android.ui.components.BannerTone
import com.opentalk.android.ui.components.ChoiceOption
import com.opentalk.android.ui.components.ChoiceSheet
import com.opentalk.android.ui.components.ConfigTextField
import com.opentalk.android.ui.components.KeyFieldState
import com.opentalk.android.ui.components.NoteText
import com.opentalk.android.ui.components.ScreenScaffold
import com.opentalk.android.ui.components.rememberMessageHost
import com.opentalk.android.ui.components.SecretField
import com.opentalk.android.ui.components.SectionHeader
import com.opentalk.android.ui.components.SettingSwitchRow
import com.opentalk.android.ui.components.SettingValueRow
import com.opentalk.android.ui.components.StatusBanner
import com.opentalk.android.ui.uiViewModel

class CleanupActions(
    val onRewriteEnabled: (Boolean) -> Unit = {},
    val onTrigger: (String) -> Unit = {},
    val onResetTrigger: () -> Unit = {},
    val onCleanupEnabled: (Boolean) -> Unit = {},
    val onPrompt: (String) -> Unit = {},
    val onResetPrompt: () -> Unit = {},
    val onProvider: (String) -> Unit = {},
    val onCleanupModel: (String) -> Unit = {},
    val onRewriteModel: (String) -> Unit = {},
    val onCustomBaseUrl: (String) -> Unit = {},
    val onAzureEndpoint: (String) -> Unit = {},
    val onAzureDeployment: (String) -> Unit = {},
    val onRewriteAzureDeployment: (String) -> Unit = {},
    val onAzureApiVersion: (String) -> Unit = {},
    val onAzureModel: (String) -> Unit = {},
    val onSaveKey: (String, String) -> Unit = { _, _ -> },
    val onRemoveKey: (String) -> Unit = {},
    val onFillerMode: (String) -> Unit = {},
    val onFuzzy: (Boolean) -> Unit = {},
    val onSpokenLineBreaks: (Boolean) -> Unit = {},
    val onRunSample: () -> Unit = {},
)

private fun CleanupViewModel.actions() = CleanupActions(
    onRewriteEnabled = this::setRewriteEnabled,
    onTrigger = this::setTrigger,
    onResetTrigger = this::resetTrigger,
    onCleanupEnabled = this::setCleanupEnabled,
    onPrompt = this::setPrompt,
    onResetPrompt = this::resetPrompt,
    onProvider = this::setProvider,
    onCleanupModel = this::setCleanupModel,
    onRewriteModel = this::setRewriteModel,
    onCustomBaseUrl = this::setCustomBaseUrl,
    onAzureEndpoint = this::setAzureEndpoint,
    onAzureDeployment = this::setAzureDeployment,
    onRewriteAzureDeployment = this::setRewriteAzureDeployment,
    onAzureApiVersion = this::setAzureApiVersion,
    onAzureModel = this::setAzureModel,
    onSaveKey = this::saveKey,
    onRemoveKey = this::removeKey,
    onFillerMode = this::setFillerMode,
    onFuzzy = this::setFuzzy,
    onSpokenLineBreaks = this::setSpokenLineBreaks,
    onRunSample = this::runSample,
)

/** Cleanup & AI settings (route `cleanup`). */
@Composable
fun CleanupScreen(onBack: () -> Unit) {
    val vm = uiViewModel { CleanupViewModel(it) }
    val state by vm.state.collectAsStateWithLifecycle()
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { vm.refresh() }
    val host = rememberMessageHost(vm.messages)
    ScreenScaffold(title = stringResource(R.string.ui_cleanup_title), onBack = onBack, snackbarHostState = host) { padding ->
        Column(Modifier.padding(padding).verticalScroll(rememberScrollState())) {
            CleanupContent(state, vm.actions())
        }
    }
}

private enum class SuggestFor { CLEANUP, REWRITE }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CleanupContent(state: CleanupUiState, actions: CleanupActions, modifier: Modifier = Modifier) {
    var providerSheet by remember { mutableStateOf(false) }
    var suggestFor by remember { mutableStateOf<SuggestFor?>(null) }
    val aiOn = state.rewriteEnabled || state.cleanupEnabled
    if (state.loading) return // the real state is a few milliseconds away (built off the main thread)

    Column(modifier) {
        if (!state.coreAvailable) StatusBanner(stringResource(R.string.ui_core_unavailable), tone = BannerTone.ERROR)

        SectionHeader(stringResource(R.string.ui_cleanup_rewrite_section))
        SettingSwitchRow(
            title = stringResource(R.string.ui_cleanup_rewrite),
            description = stringResource(R.string.ui_cleanup_rewrite_desc),
            checked = state.rewriteEnabled,
            onCheckedChange = actions.onRewriteEnabled,
        )
        if (state.rewriteEnabled) {
            ConfigTextField(
                label = stringResource(R.string.ui_cleanup_trigger),
                value = state.trigger,
                onValueChange = actions.onTrigger,
                isError = state.triggerProblem != null,
                supportingText = state.triggerProblem ?: stringResource(R.string.ui_cleanup_trigger_note),
            )
            TextButton(onClick = actions.onResetTrigger, modifier = Modifier.padding(horizontal = 8.dp)) {
                Text(stringResource(R.string.ui_cleanup_reset_default))
            }
        }

        SectionHeader(stringResource(R.string.ui_cleanup_ai_section))
        SettingSwitchRow(
            title = stringResource(R.string.ui_cleanup_ai),
            description = stringResource(R.string.ui_cleanup_ai_desc),
            checked = state.cleanupEnabled,
            onCheckedChange = actions.onCleanupEnabled,
        )
        if (state.cleanupEnabled) {
            val default = state.defaultPrompt
            ConfigTextField(
                label = stringResource(R.string.ui_cleanup_prompt),
                value = CleanupLogic.editorText(state.customPrompt, default),
                onValueChange = actions.onPrompt,
                singleLine = false,
                minLines = 4,
                supportingText = stringResource(if (state.customPrompt.isBlank()) R.string.ui_cleanup_prompt_builtin else R.string.ui_cleanup_prompt_custom),
                normalize = { CleanupLogic.editorText(CleanupLogic.storedPrompt(it, default), default) },
            )
            if (state.customPrompt.isNotBlank()) {
                TextButton(onClick = actions.onResetPrompt, modifier = Modifier.padding(horizontal = 8.dp)) {
                    Text(stringResource(R.string.ui_cleanup_reset_default))
                }
            }
        }

        if (aiOn) {
            SectionHeader(stringResource(R.string.ui_cleanup_provider_section))
            NoteText(stringResource(R.string.ui_cleanup_provider_note))
            when (state.problem) {
                AiProblem.NOT_SET_UP -> StatusBanner(stringResource(R.string.ui_cleanup_problem_setup), tone = BannerTone.WARNING)
                AiProblem.NO_KEY -> StatusBanner(stringResource(R.string.ui_cleanup_problem_key), tone = BannerTone.WARNING)
                null -> Unit
            }
            SettingValueRow(
                title = stringResource(R.string.ui_cleanup_provider),
                value = state.providerName.ifBlank { stringResource(R.string.ui_stt_provider_none) },
                onClick = { providerSheet = true },
            )
            if (state.isCustom) {
                NoteText(stringResource(R.string.ui_cleanup_custom_note))
                ConfigTextField(
                    label = stringResource(R.string.ui_cleanup_base_url),
                    value = state.customBaseUrl,
                    onValueChange = actions.onCustomBaseUrl,
                    placeholder = stringResource(R.string.ui_cleanup_base_url_hint),
                    keyboardType = KeyboardType.Uri,
                    normalize = String::trim,
                )
            }
            if (state.isAzure) {
                ConfigTextField(
                    label = stringResource(R.string.ui_cleanup_azure_endpoint),
                    value = state.azureEndpoint,
                    onValueChange = actions.onAzureEndpoint,
                    placeholder = stringResource(R.string.ui_cleanup_azure_endpoint_hint),
                    keyboardType = KeyboardType.Uri,
                    normalize = String::trim,
                )
                ConfigTextField(
                    label = stringResource(R.string.ui_cleanup_azure_deployment),
                    value = state.azureDeployment,
                    onValueChange = actions.onAzureDeployment,
                    normalize = String::trim,
                )
                ConfigTextField(
                    label = stringResource(R.string.ui_cleanup_azure_rewrite_deployment),
                    value = state.rewriteAzureDeployment,
                    onValueChange = actions.onRewriteAzureDeployment,
                    normalize = String::trim,
                )
                ConfigTextField(
                    label = stringResource(R.string.ui_cleanup_azure_version),
                    value = state.azureApiVersion,
                    onValueChange = actions.onAzureApiVersion,
                    normalize = String::trim,
                )
                ConfigTextField(
                    label = stringResource(R.string.ui_cleanup_azure_model),
                    value = state.azureModel,
                    onValueChange = actions.onAzureModel,
                    supportingText = stringResource(R.string.ui_cleanup_azure_model_note),
                    normalize = String::trim,
                )
            } else {
                if (state.cleanupEnabled) {
                    ConfigTextField(
                        label = stringResource(R.string.ui_cleanup_model),
                        value = state.cleanupModel,
                        placeholder = state.cleanupModelDefault.ifBlank { null },
                        onValueChange = actions.onCleanupModel,
                        normalize = String::trim,
                    )
                    if (state.suggestions.isNotEmpty()) {
                        TextButton(onClick = { suggestFor = SuggestFor.CLEANUP }, modifier = Modifier.padding(horizontal = 8.dp)) {
                            Text(stringResource(R.string.ui_cleanup_suggested))
                        }
                    }
                }
                if (state.rewriteEnabled) {
                    ConfigTextField(
                        label = stringResource(R.string.ui_cleanup_rewrite_model),
                        value = state.rewriteModel,
                        placeholder = state.rewriteModelDefault.ifBlank { null },
                        onValueChange = actions.onRewriteModel,
                        normalize = String::trim,
                    )
                    if (state.suggestions.isNotEmpty()) {
                        TextButton(onClick = { suggestFor = SuggestFor.REWRITE }, modifier = Modifier.padding(horizontal = 8.dp)) {
                            Text(stringResource(R.string.ui_cleanup_suggested))
                        }
                    }
                }
            }
            state.keyFields.forEach { field ->
                SecretField(
                    state = field,
                    onSave = { actions.onSaveKey(field.secretName, it) },
                    onRemove = { actions.onRemoveKey(field.secretName) },
                )
            }
        }

        SectionHeader(stringResource(R.string.ui_cleanup_device_section))
        Text(
            stringResource(R.string.ui_cleanup_filler),
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        )
        val fillers = listOf("off" to R.string.ui_cleanup_filler_off, "standard" to R.string.ui_cleanup_filler_standard, "aggressive" to R.string.ui_cleanup_filler_aggressive)
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            fillers.forEachIndexed { index, (mode, label) ->
                SegmentedButton(
                    selected = state.fillerMode == mode,
                    onClick = { actions.onFillerMode(mode) },
                    shape = SegmentedButtonDefaults.itemShape(index, fillers.size),
                ) { Text(stringResource(label)) }
            }
        }
        SettingSwitchRow(
            title = stringResource(R.string.ui_cleanup_fuzzy),
            description = stringResource(R.string.ui_cleanup_fuzzy_desc),
            checked = state.fuzzyDictionary,
            onCheckedChange = actions.onFuzzy,
        )
        SettingSwitchRow(
            title = stringResource(R.string.ui_cleanup_line_breaks),
            description = stringResource(R.string.ui_cleanup_line_breaks_desc),
            checked = state.spokenLineBreaks,
            onCheckedChange = actions.onSpokenLineBreaks,
        )

        if (aiOn) {
            SectionHeader(stringResource(R.string.ui_cleanup_sample_section))
            SampleRow(state, actions.onRunSample)
        }
    }

    if (providerSheet) {
        ChoiceSheet(
            title = stringResource(R.string.ui_cleanup_provider),
            options = state.providers,
            selectedId = state.providerId,
            onSelect = {
                actions.onProvider(it)
                providerSheet = false
            },
            onDismiss = { providerSheet = false },
        )
    }
    suggestFor?.let { which ->
        ChoiceSheet(
            title = stringResource(R.string.ui_cleanup_suggested),
            options = state.suggestions,
            selectedId = if (which == SuggestFor.CLEANUP) state.cleanupModel.ifBlank { state.cleanupModelDefault } else state.rewriteModel.ifBlank { state.rewriteModelDefault },
            onSelect = {
                if (which == SuggestFor.CLEANUP) actions.onCleanupModel(it) else actions.onRewriteModel(it)
                suggestFor = null
            },
            onDismiss = { suggestFor = null },
        )
    }
}

@Composable
private fun SampleRow(state: CleanupUiState, onRun: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = onRun, enabled = state.sampleReady && state.sample != SampleState.Running) {
                Text(stringResource(R.string.ui_cleanup_sample_run))
            }
            if (state.sample == SampleState.Running) CircularProgressIndicator(Modifier.padding(4.dp))
        }
        Text(
            stringResource(if (state.sampleReady) R.string.ui_cleanup_sample_desc else R.string.ui_cleanup_sample_not_ready),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        when (val s = state.sample) {
            is SampleState.Ok -> {
                Text(stringResource(R.string.ui_cleanup_sample_ok, s.latencyMs), style = MaterialTheme.typography.labelLarge)
                Text(s.text, style = MaterialTheme.typography.bodyMedium)
            }
            is SampleState.Failed -> Text(
                llmErrorText(s.error),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
            SampleState.Idle, SampleState.Running -> Unit
        }
    }
}

@Composable
private fun llmErrorText(error: LlmError?): String = when (error) {
    null -> stringResource(R.string.ui_cleanup_err_generic)
    LlmError.NotConfigured -> stringResource(R.string.ui_cleanup_err_not_configured)
    LlmError.Timeout -> stringResource(R.string.ui_cleanup_err_timeout)
    is LlmError.Http -> stringResource(R.string.ui_cleanup_err_http, error.status, error.detail)
    is LlmError.Network -> stringResource(R.string.ui_cleanup_err_network, error.message)
    is LlmError.InvalidOutput -> stringResource(R.string.ui_cleanup_err_rejected, error.message)
}

private fun previewState() = CleanupUiState(
    rewriteEnabled = true,
    trigger = "rewrite this concisely",
    cleanupEnabled = true,
    defaultPrompt = "You clean up dictated text.",
    providers = listOf(ChoiceOption("openrouter", "OpenRouter"), ChoiceOption("openai", "OpenAI")),
    providerId = "openrouter",
    providerName = "OpenRouter",
    cleanupModel = "",
    rewriteModel = "",
    cleanupModelDefault = "google/gemma-4-31b-it:free",
    rewriteModelDefault = "google/gemma-4-31b-it:free",
    suggestions = listOf(ChoiceOption("google/gemma-4-31b-it:free", "Gemma 4 31B")),
    keyFields = listOf(KeyFieldState("openrouter", R.string.ui_stt_key, stored = false)),
    problem = AiProblem.NO_KEY,
    sampleReady = false,
)

@Preview(showBackground = true)
@Composable
private fun CleanupScreenPreview() {
    OpenTalkTheme {
        ScreenScaffold(title = stringResource(R.string.ui_cleanup_title), onBack = {}) { padding ->
            Column(Modifier.padding(padding).verticalScroll(rememberScrollState())) {
                CleanupContent(previewState(), CleanupActions())
            }
        }
    }
}
