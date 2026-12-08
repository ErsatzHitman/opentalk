package com.opentalk.android.ui.stt

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.opentalk.android.api.OnDeviceMode
import com.opentalk.android.api.Registries
import com.opentalk.android.model.OtConfig
import com.opentalk.android.R
import com.opentalk.android.ui.ConfigEditor
import com.opentalk.android.ui.UiDeps
import com.opentalk.android.ui.UiMessage
import com.opentalk.android.ui.guardedStorage
import com.opentalk.android.ui.components.ChoiceOption
import com.opentalk.android.ui.components.KeyFieldState
import com.opentalk.android.util.OtLog
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The "Test transcription" line. */
sealed interface TestState {
    data object Idle : TestState
    data object Running : TestState
    data class Done(val outcome: SttTestOutcome) : TestState
}

data class ProviderOption(val id: String, val name: String, val recommended: Boolean)

data class SttUiState(
    /** The first value, before the state (secret reads, preflight) was built off the main thread: nothing is drawn yet. */
    val loading: Boolean = false,
    val engine: String = "cloud",
    val onDeviceAvailable: Boolean = false,
    /** The "on-device" engine is the system recognizer in LIVE mode, which may send audio to its provider's servers. */
    val onDeviceMayUseNetwork: Boolean = false,
    val coreAvailable: Boolean = true,
    val providers: List<ProviderOption> = emptyList(),
    val providerId: String = "",
    val providerName: String = "",
    /** The configured provider is not offered on Android (AssemblyAI, a hand-edited value). */
    val providerHidden: Boolean = false,
    val models: List<ChoiceOption> = emptyList(),
    val modelId: String? = null,
    val keyFields: List<KeyFieldState> = emptyList(),
    val isCustom: Boolean = false,
    val isCorti: Boolean = false,
    val customBaseUrl: String = "",
    val customModel: String = "",
    val cortiEnvironment: String = "us",
    val cortiTenant: String = "",
    val language: String = "auto",
    val configured: Boolean = false,
    val testHint: TestHint = TestHint.SWITCH_TO_CLOUD,
    val test: TestState = TestState.Idle,
)

/** Config writes of the STT screen (pure, so the mapping is unit-tested). */
internal fun OtConfig.withSttEngine(engine: String) = copy(stt = stt.copy(engine = engine))
internal fun OtConfig.withSttProvider(id: String) = copy(stt = stt.copy(provider = id))
internal fun OtConfig.withSttModel(model: String) = copy(stt = stt.copy(models = stt.models + (stt.provider to model)))
internal fun OtConfig.withCustomBaseUrl(url: String) = copy(stt = stt.copy(customBaseUrl = url.trim()))
internal fun OtConfig.withCustomModel(model: String) = copy(stt = stt.copy(customModel = model.trim()))
internal fun OtConfig.withCortiEnvironment(env: String) = copy(stt = stt.copy(cortiEnvironment = env))
internal fun OtConfig.withCortiTenant(tenant: String) = copy(stt = stt.copy(cortiTenant = tenant.trim()))
internal fun OtConfig.withLanguage(code: String) = copy(language = code)

class SttViewModel(private val deps: UiDeps) : ViewModel() {
    private val registries: Registries = try {
        deps.core.registries()
    } catch (e: Exception) {
        OtLog.e(TAG, "registries unavailable", e)
        Registries(emptyList(), emptyList())
    }
    private val runner = SttTestRunner(deps.stt, deps.sample, deps.clock)
    private val secretTick = MutableStateFlow(0)
    private val test = MutableStateFlow<TestState>(TestState.Idle)
    private var testJob: Job? = null

    /** Bumped by every change a test result depends on (desktop `test_token`): a result of an older epoch is dropped. */
    private var testEpoch = 0

    private val mutableMessages = MutableSharedFlow<UiMessage>(extraBufferCapacity = 8)

    /** One-shot snackbar messages (a key that could not be saved or removed). */
    val messages: SharedFlow<UiMessage> = mutableMessages

    private val editor = ConfigEditor(viewModelScope, deps.config, TAG)

    // The first value is cheap (no secret reads, no preflight, no JNI): the real one is built off the main thread right after.
    val state: StateFlow<SttUiState> = combine(deps.config.config, secretTick, test) { cfg, _, t -> build(cfg, t) }
        .flowOn(deps.computeDispatcher)
        .stateIn(viewModelScope, SharingStarted.Eagerly, deps.config.snapshot().let { SttUiState(loading = true, engine = it.stt.engine, language = it.language, providerId = it.stt.provider) })

    init {
        // What a test result belongs to: the STT settings, the language, and the stored keys (see [testEpoch]).
        viewModelScope.launch {
            deps.config.config.map { it.stt to it.language }.distinctUntilChanged().drop(1).collect { invalidateTest() }
        }
    }

    private fun invalidateTest() {
        testEpoch++
        testJob?.cancel()
        testJob = null
        test.value = TestState.Idle
    }

    private fun build(cfg: OtConfig, t: TestState): SttUiState {
        val offered = SttPicker.providers(registries)
        val info = SttPicker.info(registries, cfg.stt.provider)
        val hidden = info == null || !SttPicker.isOffered(info)
        val shown = info?.takeIf { !hidden }
        val modelList = shown?.let(SttPicker::models).orEmpty()
        val models = modelList.mapIndexed { i, m ->
            ChoiceOption(m.id, m.name, m.description.ifBlank { null }, recommended = i == 0)
        }
        val keyFields = shown?.let { p ->
            SttPicker.keyFields(p).map { spec ->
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
        val onDeviceMode = deps.onDevice.mode
        return SttUiState(
            engine = cfg.stt.engine,
            onDeviceAvailable = onDeviceMode != OnDeviceMode.UNAVAILABLE,
            onDeviceMayUseNetwork = onDeviceMode == OnDeviceMode.LIVE,
            coreAvailable = deps.core.available,
            providers = offered.map { ProviderOption(it.id, it.name, it.id == SttPicker.RECOMMENDED_PROVIDER) },
            providerId = cfg.stt.provider,
            providerName = shown?.name.orEmpty(),
            providerHidden = hidden,
            models = models,
            modelId = if (shown == null || shown.id == "custom") null else SttPicker.activeModel(cfg, registries),
            keyFields = keyFields,
            isCustom = shown?.id == "custom",
            isCorti = shown?.id == "corti",
            customBaseUrl = cfg.stt.customBaseUrl,
            customModel = cfg.stt.customModel,
            cortiEnvironment = cfg.stt.cortiEnvironment,
            cortiTenant = cfg.stt.cortiTenant,
            language = cfg.language,
            configured = SttPicker.isConfigured(cfg, deps.stt.preflight(cfg), onDeviceMode),
            testHint = SttPicker.testHint(cfg, shown, deps.secrets::has),
            test = t,
        )
    }

    private fun edit(transform: (OtConfig) -> OtConfig) = editor.edit(transform)

    fun setEngine(engine: String) = edit { it.withSttEngine(engine) }
    fun setProvider(id: String) = edit { it.withSttProvider(id) }
    fun setModel(id: String) = edit { it.withSttModel(id) }
    fun setCustomBaseUrl(v: String) = edit { it.withCustomBaseUrl(v) }
    fun setCustomModel(v: String) = edit { it.withCustomModel(v) }
    fun setCortiEnvironment(v: String) {
        val env = v.trim().lowercase()
        if (env == "us" || env == "eu") edit { it.withCortiEnvironment(env) }
    }
    fun setCortiTenant(v: String) = edit { it.withCortiTenant(v) }
    fun setLanguage(code: String) = edit { it.withLanguage(code) }

    /**
     * Saves a key. The value goes straight to the [com.opentalk.android.api.SecretStore]; it is never kept or logged. The
     * write encrypts and fsyncs a file, so it runs off the main thread; a failure (full disk, Keystore error) is shown.
     */
    fun saveKey(secretName: String, value: String) {
        invalidateTest()
        viewModelScope.launch {
            guardedStorage(TAG, { mutableMessages.tryEmit(UiMessage.Text(R.string.ui_err_key_save)) }) {
                withContext(deps.ioDispatcher) { deps.secrets.set(secretName, value) }
            }
            secretTick.update { it + 1 }
        }
    }

    fun removeKey(secretName: String) {
        invalidateTest()
        viewModelScope.launch {
            guardedStorage(TAG, { mutableMessages.tryEmit(UiMessage.Text(R.string.ui_err_key_remove)) }) {
                withContext(deps.ioDispatcher) { deps.secrets.remove(secretName) }
            }
            secretTick.update { it + 1 }
        }
    }

    /** Re-reads secrets and availability (called on resume). */
    fun refresh() = secretTick.update { it + 1 }

    fun runTest() {
        if (!state.value.testHint.ready || testJob?.isActive == true) return
        test.value = TestState.Running
        val epoch = testEpoch
        testJob = viewModelScope.launch {
            val outcome = runner.run(deps.config.snapshot())
            if (epoch == testEpoch) test.value = TestState.Done(outcome)
        }
    }

    private companion object {
        const val TAG = "SttViewModel"
    }
}
