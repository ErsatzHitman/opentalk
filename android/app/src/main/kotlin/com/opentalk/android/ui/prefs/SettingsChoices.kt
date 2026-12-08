package com.opentalk.android.ui.prefs

import androidx.annotation.StringRes
import com.opentalk.android.R
import com.opentalk.android.api.MicDevice
import com.opentalk.android.util.SecretNames

/** Choice tables and value mappings of the Preferences and Privacy screens (port of `core/settings_logic.rs`). */
object SettingsChoices {
    /** Theme values of `OtConfig.theme`. */
    val themes: List<Pair<String, Int>> = listOf(
        "auto" to R.string.ui_theme_auto,
        "light" to R.string.ui_theme_light,
        "dark" to R.string.ui_theme_dark,
    )

    /** Retention choices: (days, label); 0 keeps everything (`RETENTION`). */
    val retention: List<Pair<Int, Int>> = listOf(
        0 to R.string.ui_retention_forever,
        7 to R.string.ui_retention_7,
        30 to R.string.ui_retention_30,
        90 to R.string.ui_retention_90,
        365 to R.string.ui_retention_365,
    )

    /**
     * Index in [retention] of [days]. An unlisted value (hand-edited config) shows the nearest LONGER period so
     * nothing is displayed as shorter than what is enforced (`retention_index`).
     */
    fun retentionIndex(days: Int): Int {
        retention.indexOfFirst { it.first == days }.takeIf { it >= 0 }?.let { return it }
        return retention.indexOfFirst { it.first != 0 && it.first >= days }.takeIf { it >= 0 } ?: 0
    }

    @StringRes
    fun retentionLabel(days: Int): Int = retention[retentionIndex(days)].second

    /** Filler word modes of `OtConfig.fillerMode`. */
    val fillerModes: List<Pair<String, Int>> = listOf(
        "off" to R.string.ui_cleanup_filler_off,
        "standard" to R.string.ui_cleanup_filler_standard,
        "aggressive" to R.string.ui_cleanup_filler_aggressive,
    )

    const val BUBBLE_SIZE_MIN = 32
    const val BUBBLE_SIZE_MAX = 64
    const val BUBBLE_OPACITY_MIN = 0.4f
    const val BUBBLE_OPACITY_MAX = 1.0f

    fun clampBubbleSize(dp: Int): Int = dp.coerceIn(BUBBLE_SIZE_MIN, BUBBLE_SIZE_MAX)

    fun clampBubbleOpacity(v: Float): Float = v.coerceIn(BUBBLE_OPACITY_MIN, BUBBLE_OPACITY_MAX)

    /** What the mic row shows for the stored device id. */
    sealed interface MicChoice {
        data object SystemDefault : MicChoice

        /** A stored id that is no longer connected. */
        data object Unavailable : MicChoice
        data class Device(val label: String) : MicChoice
    }

    fun micChoice(id: Int?, devices: List<MicDevice>, key: String? = null): MicChoice = when {
        key != null -> devices.firstOrNull { it.key == key }?.let { MicChoice.Device(it.label) } ?: MicChoice.Unavailable
        id == null -> MicChoice.SystemDefault
        else -> devices.firstOrNull { it.id == id }?.let { MicChoice.Device(it.label) } ?: MicChoice.Unavailable
    }

    /** Every secret the app can hold; "Reset app data" removes them all. */
    val allSecretNames: List<String> = listOf(
        SecretNames.OPENAI, SecretNames.GROQ, SecretNames.XAI, SecretNames.MISTRAL, SecretNames.GEMINI,
        SecretNames.DEEPGRAM, SecretNames.ASSEMBLYAI, SecretNames.TINFOIL, SecretNames.OPENROUTER, SecretNames.ANTHROPIC,
        SecretNames.CUSTOM_STT, SecretNames.CUSTOM_LLM, SecretNames.CORTI_CLIENT_ID, SecretNames.CORTI_CLIENT_SECRET,
        SecretNames.AZURE_OPENAI, SecretNames.AWS_ACCESS_KEY_ID, SecretNames.AWS_SECRET_ACCESS_KEY,
        SecretNames.VERTEX_SERVICE_ACCOUNT_JSON,
    )
}
