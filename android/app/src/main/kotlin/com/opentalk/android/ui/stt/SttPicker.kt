package com.opentalk.android.ui.stt

import androidx.annotation.StringRes
import com.opentalk.android.R
import com.opentalk.android.api.OnDeviceMode
import com.opentalk.android.api.Registries
import com.opentalk.android.api.SttModelInfo
import com.opentalk.android.api.SttProviderInfo
import com.opentalk.android.model.OtConfig
import com.opentalk.android.model.SttException
import com.opentalk.android.model.SttProviderId
import com.opentalk.android.model.sttModel
import com.opentalk.android.util.SecretNames

/** One secret a provider needs: its store name, label and where to get it. */
data class KeySpec(
    val secretName: String,
    @StringRes val labelRes: Int,
    @StringRes val hintRes: Int? = null,
    val keyUrl: String? = null,
    val required: Boolean = true,
)

/** Why "Test transcription" is or is not available (the desktop hints). */
enum class TestHint(@StringRes val res: Int, val ready: Boolean) {
    SWITCH_TO_CLOUD(R.string.ui_stt_test_hint_cloud, false),
    ENTER_BASE_URL(R.string.ui_stt_test_hint_url, false),
    SAVE_CORTI(R.string.ui_stt_test_hint_corti, false),
    SAVE_KEY(R.string.ui_stt_test_hint_key, false),
    READY(R.string.ui_stt_test_hint_ready, true),
}

/**
 * What the Android speech-to-text pickers offer (PLAN D10, section 13): Android has no streaming, so
 * streaming-only models are never listed, and a provider whose models are all streaming-only (AssemblyAI) is hidden.
 * The self-hosted Custom endpoint has no model list by design and is always offered.
 */
object SttPicker {
    const val RECOMMENDED_PROVIDER = "openai"

    /** True when [p] can be chosen on Android. */
    fun isOffered(p: SttProviderInfo): Boolean =
        SttProviderId.fromWire(p.id) != null && (p.id == SttProviderId.CUSTOM.wire || p.models.any { !it.streamingOnly })

    fun providers(reg: Registries): List<SttProviderInfo> = reg.stt.filter(::isOffered)

    /** The model radios of [p]: batch-capable models only. */
    fun models(p: SttProviderInfo): List<SttModelInfo> = p.models.filter { !it.streamingOnly }

    fun info(reg: Registries, providerId: String): SttProviderInfo? = reg.stt.firstOrNull { it.id == providerId }

    /** The model in effect for [cfg]'s provider (never streaming-only, see `OtConfig.sttModel`). */
    fun activeModel(cfg: OtConfig, reg: Registries): String = cfg.sttModel(reg)

    /** The key fields of [p] (desktop `stt.rs`): Corti has an OAuth client id + secret, Custom an optional key. */
    fun keyFields(p: SttProviderInfo): List<KeySpec> = when (p.id) {
        SttProviderId.CORTI.wire -> listOf(
            KeySpec(SecretNames.CORTI_CLIENT_ID, R.string.ui_stt_key_client_id, R.string.ui_stt_key_client_id_hint, p.keyUrl.ifBlank { null }),
            KeySpec(SecretNames.CORTI_CLIENT_SECRET, R.string.ui_stt_key_client_secret, R.string.ui_stt_key_client_secret_hint),
        )
        SttProviderId.CUSTOM.wire -> listOf(KeySpec(p.secretName, R.string.ui_stt_key_optional, required = false))
        else -> listOf(KeySpec(p.secretName, R.string.ui_stt_key, keyUrl = p.keyUrl.ifBlank { null }))
    }

    /** The state of "Test transcription": cloud engine, the provider's required keys (or Custom's URL) present. */
    fun testHint(cfg: OtConfig, info: SttProviderInfo?, hasSecret: (String) -> Boolean): TestHint {
        if (cfg.stt.engine != "cloud" || info == null) return TestHint.SWITCH_TO_CLOUD
        return when (info.id) {
            SttProviderId.CUSTOM.wire -> if (cfg.stt.customBaseUrl.isBlank()) TestHint.ENTER_BASE_URL else TestHint.READY
            SttProviderId.CORTI.wire ->
                if (keyFields(info).all { hasSecret(it.secretName) }) TestHint.READY else TestHint.SAVE_CORTI
            else -> if (hasSecret(info.secretName)) TestHint.READY else TestHint.SAVE_KEY
        }
    }

    /**
     * Whether speech-to-text is set up: the on-device recognizer exists, or the cloud provider passes
     * `SttService.preflight` ([preflight] == null).
     */
    fun isConfigured(cfg: OtConfig, preflight: SttException?, onDevice: OnDeviceMode): Boolean =
        if (cfg.stt.engine == "local") onDevice != OnDeviceMode.UNAVAILABLE else preflight == null
}
