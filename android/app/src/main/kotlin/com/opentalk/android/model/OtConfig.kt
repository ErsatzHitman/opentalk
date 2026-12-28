package com.opentalk.android.model

import com.opentalk.android.api.Registries
import com.opentalk.android.core.CoreJson
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * Mirrors the `rust/shared/core/config.rs` JSON key names for every key the Rust core reads. Kotlin persists it with
 * `Json { encodeDefaults = true; ignoreUnknownKeys = true; explicitNulls = false }` ([CoreJson.json]).
 *
 * It is NEVER passed to Rust as is: every [com.opentalk.android.api.TextCore] call that takes a config sends
 * [toCoreJson], which removes the Android-only keys. serde ignores unknown keys but REJECTS a known key with the
 * wrong type (desktop `mic_device_id` is `Option<String>`), so an Android-only setting must never reuse a desktop
 * key name with another type. Rule for adding a field: either it exists in desktop `Config` with the same JSON
 * type, or it is listed in [ANDROID_ONLY_KEYS]. `CoreConfigContractTest` and Rust `tests/config_contract.rs`
 * enforce this against `testdata/core_config_full.json`.
 */
@Serializable
data class OtConfig(
    val version: Int = 3,
    val theme: String = "auto",                       // auto|light|dark
    @SerialName("audio_cues") val audioCues: Boolean = true,
    @SerialName("pause_media") val pauseMedia: Boolean = true,        // Android default differs from desktop (false): audio focus is cheap
    @SerialName("auto_paste") val autoPaste: Boolean = true,
    @SerialName("keep_in_clipboard") val keepInClipboard: Boolean = false,
    @SerialName("smart_spacing") val smartSpacing: Boolean = true,
    @SerialName("show_app_bubble") val showAppBubble: Boolean = true,
    val language: String = "auto",
    @SerialName("mic_device_android") val micDeviceAndroid: Int? = null, // AudioDeviceInfo.id; null = default. Android-only key (the desktop key `mic_device_id` is a String and is not used here). The framework reassigns ids across reconnects and reboots, so it is only the fallback of an older config: see `micDeviceKey`
    @SerialName("mic_device_android_key") val micDeviceKey: String? = null, // stable identity of the chosen input (type|name|address, `MicDevices.keyOf`); resolved to a current id on every start. Android-only key
    @SerialName("activation_mode") val activationMode: String = "tap",// reserved; only "tap" in v1
    val stt: SttConfig = SttConfig(),
    @SerialName("filler_mode") val fillerMode: String = "standard",   // off|standard|aggressive
    @SerialName("fuzzy_dictionary") val fuzzyDictionary: Boolean = true,
    @SerialName("spoken_line_breaks") val spokenLineBreaks: Boolean = false,
    @SerialName("ai_cleanup") val aiCleanup: AiCleanupConfig = AiCleanupConfig(),
    @SerialName("rewrite_trigger") val rewriteTrigger: String = "rewrite this concisely",
    val dictionary: List<String> = emptyList(),
    val snippets: List<Snippet> = emptyList(),
    @SerialName("history_enabled") val historyEnabled: Boolean = true,
    @SerialName("history_retention_days") val historyRetentionDays: Int = 0,
    @SerialName("keep_failed_audio") val keepFailedAudio: Boolean = true,
    @SerialName("save_discarded") val saveDiscarded: Boolean = false,
    val bubble: BubblePrefs = BubblePrefs(),          // Android only, removed by toCoreJson()
)

/** Keys that exist only in the Android file; [toCoreJson] drops them. */
val ANDROID_ONLY_KEYS: Set<String> = setOf("bubble", "mic_device_android", "mic_device_android_key")

@Serializable
data class Snippet(val trigger: String, val replacement: String)

@Serializable
data class SttConfig(
    val engine: String = "cloud",                     // "cloud" | "local" (local == Android on-device recognizer)
    @SerialName("local_model") val localModel: String = "",
    val provider: String = "openai",                  // SttProviderId.wire; must ALWAYS be a valid desktop value (Rust enum)
    val models: Map<String, String> = emptyMap(),
    @SerialName("prefer_streaming") val preferStreaming: Boolean = false,   // reserved, ignored in v1
    @SerialName("custom_base_url") val customBaseUrl: String = "",
    @SerialName("custom_model") val customModel: String = "whisper-1",
    @SerialName("corti_environment") val cortiEnvironment: String = "us",
    @SerialName("corti_tenant") val cortiTenant: String = "base",
    @SerialName("timeout_ms") val timeoutMs: Long = 30_000,
)

@Serializable
data class AiCleanupConfig(
    val enabled: Boolean = false,
    val provider: String = "openrouter",
    val models: Map<String, String> = emptyMap(),
    @SerialName("rewrite_models") val rewriteModels: Map<String, String> = emptyMap(),
    @SerialName("rewrite_azure_deployment") val rewriteAzureDeployment: String = "",
    @SerialName("custom_base_url") val customBaseUrl: String = "",
    @SerialName("custom_prompt") val customPrompt: String = "",
    @SerialName("timeout_ms") val timeoutMs: Long = 4_000,
    @SerialName("rewrite_enabled") val rewriteEnabled: Boolean = true,
    @SerialName("rewrite_timeout_ms") val rewriteTimeoutMs: Long = 30_000,
    @SerialName("azure_endpoint") val azureEndpoint: String = "",
    @SerialName("azure_deployment") val azureDeployment: String = "",
    @SerialName("azure_api_version") val azureApiVersion: String = "2024-10-21",
    @SerialName("azure_model") val azureModel: String = "",
    @SerialName("bedrock_region") val bedrockRegion: String = "us-east-1",
    @SerialName("vertex_project") val vertexProject: String = "",
    @SerialName("vertex_location") val vertexLocation: String = "us-central1",
)

@Serializable
data class BubblePrefs(
    val enabled: Boolean = false,                     // user turned the bubble on (service should run)
    val visible: Boolean = true,                      // false after drag-to-X "hide"
    @SerialName("size_dp") val sizeDp: Int = 40,      // idle circle diameter, 32..64
    val opacity: Float = 1.0f,                        // idle-state paint alpha, 0.4..1.0
    val edge: String = "right",                       // left|right (last snapped edge)
    @SerialName("y_fraction") val yFraction: Float = 0.6f,   // vertical centre / usable screen height
    @SerialName("start_on_boot") val startOnBoot: Boolean = false,
    val haptics: Boolean = true,
    @SerialName("onboarding_done") val onboardingDone: Boolean = false,
)

/**
 * The only way a config reaches Rust: encodes to a [JsonObject], removes [ANDROID_ONLY_KEYS], stringifies.
 */
fun OtConfig.toCoreJson(json: Json = CoreJson.json): String {
    val full = json.encodeToJsonElement(OtConfig.serializer(), this) as JsonObject
    return JsonObject(full.filterKeys { it !in ANDROID_ONLY_KEYS }).toString()
}

/**
 * Model of the active STT provider (desktop `stt_model()` plus the Android rule): NEVER returns a streaming-only
 * model, because Android has no streaming. A configured streaming-only model falls back to the provider's default;
 * a provider with no batch model at all (AssemblyAI) yields its default anyway and is reported by
 * `SttService.preflight` as `NOT_CONFIGURED`.
 */
fun OtConfig.sttModel(reg: Registries): String {
    if (stt.provider == SttProviderId.CUSTOM.wire) {
        return stt.customModel.ifBlank { "whisper-1" }
    }
    val info = reg.stt.firstOrNull { it.id == stt.provider } ?: return stt.models[stt.provider].orEmpty()
    fun isBatch(id: String) = info.models.none { it.id == id && it.streamingOnly }
    val configured = stt.models[stt.provider]?.takeIf { it.isNotEmpty() }
    if (configured != null && isBatch(configured)) return configured
    if (info.defaultModel.isNotEmpty() && isBatch(info.defaultModel)) return info.defaultModel
    return info.models.firstOrNull { !it.streamingOnly }?.id ?: info.defaultModel
}

/**
 * Model [task] uses with the active LLM provider (desktop `llm_model_for`): cleanup reads `models`, both rewrite
 * tasks read `rewrite_models`; blank falls back to the registry default.
 */
fun OtConfig.llmModel(task: LlmTask, reg: Registries): String {
    val ai = aiCleanup
    val models = if (task == LlmTask.CLEANUP) ai.models else ai.rewriteModels
    val configured = models[ai.provider]?.trim().orEmpty()
    if (configured.isNotEmpty()) return configured
    return reg.llm.firstOrNull { it.id == ai.provider }?.defaultModel.orEmpty()
}

/** The trigger phrase to detect, or null when voice rewrite is off (toggle off or blank phrase). */
fun OtConfig.rewriteTriggerEffective(): String? {
    val t = rewriteTrigger.trim()
    return if (aiCleanup.rewriteEnabled && t.isNotEmpty()) t else null
}

private val THEMES = setOf("auto", "light", "dark")
private val FILLER_MODES = setOf("off", "standard", "aggressive")
private val ACTIVATION_MODES = setOf("tap", "hold")
private val STT_ENGINES = setOf("cloud", "local")

/**
 * Used by `ConfigMigration` on load: coerces enum-like strings to a value Rust accepts, drops model-map keys that
 * are not provider ids, and clamps negative numbers to 0, so a hand-edited file can never make a core call fail.
 * Valid provider ids come from [reg] (the Rust registries) and fall back to the enums when the registry is empty.
 */
fun OtConfig.normalized(reg: Registries): OtConfig {
    val sttIds = reg.stt.map { it.id }.ifEmpty { SttProviderId.entries.map { it.wire } }.toSet()
    val llmIds = reg.llm.map { it.id }.ifEmpty { LlmProviderId.entries.map { it.wire } }.toSet()
    return copy(
        version = version.coerceAtLeast(0),
        theme = theme.takeIf { it in THEMES } ?: "auto",
        fillerMode = fillerMode.takeIf { it in FILLER_MODES } ?: "standard",
        activationMode = activationMode.takeIf { it in ACTIVATION_MODES } ?: "tap",
        historyRetentionDays = historyRetentionDays.coerceAtLeast(0),
        stt = stt.copy(
            engine = stt.engine.takeIf { it in STT_ENGINES } ?: "cloud",
            provider = stt.provider.takeIf { it in sttIds && SttProviderId.fromWire(it) != null } ?: SttProviderId.OPENAI.wire,
            models = stt.models.filterKeys { it in sttIds },
            timeoutMs = stt.timeoutMs.coerceAtLeast(0),
        ),
        aiCleanup = aiCleanup.copy(
            provider = aiCleanup.provider.takeIf { it in llmIds && LlmProviderId.fromWire(it) != null } ?: LlmProviderId.OPENROUTER.wire,
            models = aiCleanup.models.filterKeys { it in llmIds },
            rewriteModels = aiCleanup.rewriteModels.filterKeys { it in llmIds },
            timeoutMs = aiCleanup.timeoutMs.coerceAtLeast(0),
            rewriteTimeoutMs = aiCleanup.rewriteTimeoutMs.coerceAtLeast(0),
        ),
    )
}
