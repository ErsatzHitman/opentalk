package com.opentalk.android.ui.cleanup

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.opentalk.android.api.Registries
import com.opentalk.android.model.LlmError
import com.opentalk.android.model.LlmProviderId
import com.opentalk.android.model.LlmTask
import com.opentalk.android.model.OtConfig
import com.opentalk.android.model.llmModel
import com.opentalk.android.R
import com.opentalk.android.ui.ConfigEditor
import com.opentalk.android.ui.UiDeps
import com.opentalk.android.ui.UiMessage
import com.opentalk.android.ui.guardedStorage
import com.opentalk.android.ui.components.ChoiceOption
import com.opentalk.android.ui.components.KeyFieldState
import com.opentalk.android.ui.prefs.Languages
import com.opentalk.android.util.OtLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** "Run on a sample". */
sealed interface SampleState {
    data object Idle : SampleState
    data object Running : SampleState
    data class Ok(val text: String, val latencyMs: Long) : SampleState
    data class Failed(val error: LlmError?) : SampleState
}

data class CleanupUiState(
    /** The first value, before the state (secret reads, JNI checks) was built off the main thread: nothing is drawn yet. */
    val loading: Boolean = false,
    val coreAvailable: Boolean = true,
    val rewriteEnabled: Boolean = true,
    val trigger: String = "",
    /** The Settings message from `checkTriggerPhrase`, or null when the phrase is usable. */
    val triggerProblem: String? = null,
    val cleanupEnabled: Boolean = false,
    val defaultPrompt: String = "",
    val customPrompt: String = "",
    val providers: List<ChoiceOption> = emptyList(),
    val providerId: String = "",
    val providerName: String = "",
    val isCustom: Boolean = false,
    val isAzure: Boolean = false,
    /** The model the user stored for the provider; "" when unset (the field then shows [cleanupModelDefault] as its hint). */
    val cleanupModel: String = "",
    val rewriteModel: String = "",
    /** What runs when the stored model is blank: the registry default of the provider. */
    val cleanupModelDefault: String = "",
    val rewriteModelDefault: String = "",
    val suggestions: List<ChoiceOption> = emptyList(),
    val customBaseUrl: String = "",
    val azureEndpoint: String = "",
    val azureDeployment: String = "",
    val rewriteAzureDeployment: String = "",
    val azureApiVersion: String = "",
    val azureModel: String = "",
    val keyFields: List<KeyFieldState> = emptyList(),
    val problem: AiProblem? = null,
    val sampleReady: Boolean = false,
    val sample: SampleState = SampleState.Idle,
    val fillerMode: String = "standard",
    val fuzzyDictionary: Boolean = true,
    val spokenLineBreaks: Boolean = false,
)

/** Config writes of the Cleanup screen (pure, unit-tested). */
internal fun OtConfig.withRewriteEnabled(on: Boolean) = copy(aiCleanup = aiCleanup.copy(rewriteEnabled = on))
internal fun OtConfig.withRewriteTrigger(phrase: String) = copy(rewriteTrigger = phrase)
internal fun OtConfig.withCleanupEnabled(on: Boolean) = copy(aiCleanup = aiCleanup.copy(enabled = on))
internal fun OtConfig.withCustomPrompt(stored: String) = copy(aiCleanup = aiCleanup.copy(customPrompt = stored))
internal fun OtConfig.withAiProvider(id: String) = copy(aiCleanup = aiCleanup.copy(provider = id))
internal fun OtConfig.withCleanupModel(model: String): OtConfig {
    val m = model.trim()
    val models = if (m.isEmpty()) aiCleanup.models - aiCleanup.provider else aiCleanup.models + (aiCleanup.provider to m)
    return copy(aiCleanup = aiCleanup.copy(models = models))
}
internal fun OtConfig.withRewriteModel(model: String): OtConfig {
    val m = model.trim()
    val models = if (m.isEmpty()) aiCleanup.rewriteModels - aiCleanup.provider else aiCleanup.rewriteModels + (aiCleanup.provider to m)
    return copy(aiCleanup = aiCleanup.copy(rewriteModels = models))
}
internal fun OtConfig.withAiCustomBaseUrl(v: String) = copy(aiCleanup = aiCleanup.copy(customBaseUrl = v.trim()))
internal fun OtConfig.withAzureEndpoint(v: String) = copy(aiCleanup = aiCleanup.copy(azureEndpoint = v.trim()))
internal fun OtConfig.withAzureDeployment(v: String) = copy(aiCleanup = aiCleanup.copy(azureDeployment = v.trim()))
internal fun OtConfig.withRewriteAzureDeployment(v: String) = copy(aiCleanup = aiCleanup.copy(rewriteAzureDeployment = v.trim()))
internal fun OtConfig.withAzureApiVersion(v: String) = copy(aiCleanup = aiCleanup.copy(azureApiVersion = v.trim()))
internal fun OtConfig.withAzureModel(v: String) = copy(aiCleanup = aiCleanup.copy(azureModel = v.trim()))
internal fun OtConfig.withFillerMode(mode: String) = copy(fillerMode = mode)
internal fun OtConfig.withFuzzyDictionary(on: Boolean) = copy(fuzzyDictionary = on)
internal fun OtConfig.withSpokenLineBreaks(on: Boolean) = copy(spokenLineBreaks = on)

class CleanupViewModel(private val deps: UiDeps) : ViewModel() {
    private val registries: Registries = try {
        deps.core.registries()
    } catch (e: Exception) {
        OtLog.e(TAG, "registries unavailable", e)
        Registries(emptyList(), emptyList())
    }
    private val defaultPrompts = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** The default cleanup prompt for the transcription language, as the pipeline builds it (desktop `CleanupPage.enter`). */
    private fun defaultPromptFor(language: String): String = defaultPrompts.getOrPut(language) {
        try {
            deps.core.cleanupSystemPrompt("", language, emptyList())
        } catch (e: Exception) {
            OtLog.w(TAG, "default prompt unavailable")
            ""
        }
    }

    /** What the user typed in the trigger field; only a usable phrase reaches the config. */
    private val triggerDraft = MutableStateFlow<String?>(null)
    private val secretTick = MutableStateFlow(0)
    private val sample = MutableStateFlow<SampleState>(SampleState.Idle)
    private var sampleJob: Job? = null

    /** Bumped by every change a sample result depends on (desktop `test_token`): a result of an older epoch is dropped. */
    private var sampleEpoch = 0

    private val mutableMessages = MutableSharedFlow<UiMessage>(extraBufferCapacity = 8)

    /** One-shot snackbar messages (a key that could not be saved or removed). */
    val messages: SharedFlow<UiMessage> = mutableMessages

    private val editor = ConfigEditor(viewModelScope, deps.config, TAG)

    // The first value is cheap (no secret reads, no JNI): the real one is built off the main thread right after.
    val state: StateFlow<CleanupUiState> = combine(deps.config.config, triggerDraft, secretTick, sample) { cfg, draft, _, s ->
        build(cfg, draft, s)
    }.flowOn(deps.computeDispatcher).stateIn(viewModelScope, SharingStarted.Eagerly, CleanupUiState(loading = true))

    init {
        // A sample result belongs to the AI settings and the keys it ran with.
        viewModelScope.launch {
            deps.config.config.map { it.aiCleanup to it.language }.distinctUntilChanged().drop(1).collect { invalidateSample() }
        }
    }

    private fun invalidateSample() {
        sampleEpoch++
        sampleJob?.cancel()
        sampleJob = null
        sample.value = SampleState.Idle
    }

    private fun checkTrigger(phrase: String, cfg: OtConfig): String? = try {
        deps.core.checkTriggerPhrase(phrase, cfg.fillerMode, Languages.hintFor(cfg.language))
    } catch (e: Exception) {
        null
    }

    private fun build(cfg: OtConfig, draft: String?, s: SampleState): CleanupUiState {
        val ai = cfg.aiCleanup
        val providers = CleanupLogic.providers(registries)
        val info = providers.firstOrNull { it.id == ai.provider }
        val trigger = draft ?: cfg.rewriteTrigger
        val keyFields = info?.let { p ->
            CleanupLogic.keyFields(p).map { spec ->
                val stored = deps.secrets.has(spec.secretName)
                KeyFieldState(
                    secretName = spec.secretName,
                    labelRes = spec.labelRes,
                    stored = stored,
                    masked = if (stored) deps.secrets.get(spec.secretName)?.let(deps.secrets::mask) else null,
                    keyUrl = spec.keyUrl,
                    hintRes = spec.hintRes,
                )
            }
        }.orEmpty()
        return CleanupUiState(
            coreAvailable = deps.core.available,
            rewriteEnabled = ai.rewriteEnabled,
            trigger = trigger,
            triggerProblem = if (ai.rewriteEnabled && trigger.isNotBlank()) checkTrigger(trigger, cfg) else null,
            cleanupEnabled = ai.enabled,
            defaultPrompt = defaultPromptFor(cfg.language),
            customPrompt = ai.customPrompt,
            providers = providers.map { ChoiceOption(it.id, it.name) },
            providerId = ai.provider,
            providerName = info?.name.orEmpty(),
            isCustom = ai.provider == LlmProviderId.CUSTOM.wire,
            isAzure = ai.provider == LlmProviderId.AZURE_OPENAI.wire,
            // The stored value, not the effective one: binding the field to the effective model would refill the registry
            // default as soon as the user clears the field, and the next keystroke would be appended to it.
            cleanupModel = ai.models[ai.provider]?.trim().orEmpty(),
            rewriteModel = ai.rewriteModels[ai.provider]?.trim().orEmpty(),
            cleanupModelDefault = cfg.llmModel(LlmTask.CLEANUP, registries),
            rewriteModelDefault = cfg.llmModel(LlmTask.REWRITE, registries),
            suggestions = info?.models?.map { ChoiceOption(it.id, it.name) }.orEmpty(),
            customBaseUrl = ai.customBaseUrl,
            azureEndpoint = ai.azureEndpoint,
            azureDeployment = ai.azureDeployment,
            rewriteAzureDeployment = ai.rewriteAzureDeployment,
            azureApiVersion = ai.azureApiVersion,
            azureModel = ai.azureModel,
            keyFields = keyFields,
            problem = CleanupLogic.problem(cfg, registries, deps.secrets::has),
            sampleReady = CleanupLogic.problem(cfg, registries, deps.secrets::has, forSample = true) == null && info != null,
            sample = s,
            fillerMode = cfg.fillerMode,
            fuzzyDictionary = cfg.fuzzyDictionary,
            spokenLineBreaks = cfg.spokenLineBreaks,
        )
    }

    private fun edit(transform: (OtConfig) -> OtConfig) = editor.edit(transform)

    fun setRewriteEnabled(on: Boolean) = edit { it.withRewriteEnabled(on) }

    /** Live validation: the phrase is saved only when `checkTriggerPhrase` accepts it. */
    fun setTrigger(phrase: String) {
        triggerDraft.value = phrase
        if (phrase.isBlank() || checkTrigger(phrase, deps.config.snapshot()) == null) {
            edit { it.withRewriteTrigger(phrase) }
        }
    }

    fun resetTrigger() {
        triggerDraft.value = null
        edit { it.withRewriteTrigger(OtConfig().rewriteTrigger) }
    }

    fun setCleanupEnabled(on: Boolean) = edit { it.withCleanupEnabled(on) }

    /** [edited] is the editor text; the default text is stored as "" (`stored_prompt`). */
    fun setPrompt(edited: String) = edit { it.withCustomPrompt(CleanupLogic.storedPrompt(edited, defaultPromptFor(it.language))) }
    fun resetPrompt() = edit { it.withCustomPrompt("") }
    fun setProvider(id: String) = edit { it.withAiProvider(id) }
    fun setCleanupModel(v: String) = edit { it.withCleanupModel(v) }
    fun setRewriteModel(v: String) = edit { it.withRewriteModel(v) }
    fun setCustomBaseUrl(v: String) = edit { it.withAiCustomBaseUrl(v) }
    fun setAzureEndpoint(v: String) = edit { it.withAzureEndpoint(v) }
    fun setAzureDeployment(v: String) = edit { it.withAzureDeployment(v) }
    fun setRewriteAzureDeployment(v: String) = edit { it.withRewriteAzureDeployment(v) }
    fun setAzureApiVersion(v: String) = edit { it.withAzureApiVersion(v) }
    fun setAzureModel(v: String) = edit { it.withAzureModel(v) }
    fun setFillerMode(mode: String) = edit { it.withFillerMode(mode) }
    fun setFuzzy(on: Boolean) = edit { it.withFuzzyDictionary(on) }
    fun setSpokenLineBreaks(on: Boolean) = edit { it.withSpokenLineBreaks(on) }

    fun saveKey(secretName: String, value: String) {
        invalidateSample()
        viewModelScope.launch {
            guardedStorage(TAG, { mutableMessages.tryEmit(UiMessage.Text(R.string.ui_err_key_save)) }) {
                withContext(deps.ioDispatcher) { deps.secrets.set(secretName, value) }
            }
            secretTick.update { it + 1 }
        }
    }

    fun removeKey(secretName: String) {
        invalidateSample()
        viewModelScope.launch {
            guardedStorage(TAG, { mutableMessages.tryEmit(UiMessage.Text(R.string.ui_err_key_remove)) }) {
                withContext(deps.ioDispatcher) { deps.secrets.remove(secretName) }
            }
            secretTick.update { it + 1 }
        }
    }

    fun refresh() = secretTick.update { it + 1 }

    /** Sends [CleanupLogic.SAMPLE_TEXT] to the model of the feature in use (the cleanup's, or the rewrite's when only that is on). */
    fun runSample() {
        if (!state.value.sampleReady || sampleJob?.isActive == true) return
        sample.value = SampleState.Running
        val epoch = sampleEpoch
        sampleJob = viewModelScope.launch {
            val cfg = CleanupLogic.sampleConfig(deps.config.snapshot())
            val result = try {
                val result = deps.text.clean(CleanupLogic.SAMPLE_TEXT, Languages.hintFor(cfg.language), SAMPLE_SPEECH_MS, cfg)
                val error = result.cleanupError
                if (error != null) SampleState.Failed(error) else SampleState.Ok(result.text, result.cleanupMs)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                OtLog.w(TAG, "sample failed: ${e.javaClass.simpleName}")
                SampleState.Failed(null)
            }
            if (epoch == sampleEpoch) sample.value = result
        }
    }

    private companion object {
        const val TAG = "CleanupViewModel"
        const val SAMPLE_SPEECH_MS = 5_000L
    }
}
