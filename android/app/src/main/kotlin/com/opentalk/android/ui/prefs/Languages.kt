package com.opentalk.android.ui.prefs

/** One transcription language: the code stored in `OtConfig.language` and the label shown in the picker. */
data class Language(val code: String, val label: String)

/**
 * The transcription languages of desktop `core/settings_logic.rs` `LANGUAGES` (compact copy of OpenWhispr's
 * languageRegistry: code + label). "auto" omits the language parameter. Order: Auto-detect first, then
 * alphabetical by label. The desktop table has 61 entries (the plan text says 62; the source is the truth).
 */
object Languages {
    const val AUTO = "auto"

    val all: List<Language> = listOf(
        Language("auto", "Auto-detect"),
        Language("af", "Afrikaans"),
        Language("ar", "Arabic"),
        Language("hy", "Armenian"),
        Language("az", "Azerbaijani"),
        Language("be", "Belarusian"),
        Language("bs", "Bosnian"),
        Language("bg", "Bulgarian"),
        Language("ca", "Catalan"),
        Language("zh-CN", "Chinese (Simplified)"),
        Language("zh-TW", "Chinese (Traditional)"),
        Language("hr", "Croatian"),
        Language("cs", "Czech"),
        Language("da", "Danish"),
        Language("nl", "Dutch"),
        Language("en-US", "English (US)"),
        Language("en-GB", "English (UK)"),
        Language("et", "Estonian"),
        Language("fi", "Finnish"),
        Language("fr", "French"),
        Language("gl", "Galician"),
        Language("de", "German"),
        Language("el", "Greek"),
        Language("he", "Hebrew"),
        Language("hi", "Hindi"),
        Language("hu", "Hungarian"),
        Language("is", "Icelandic"),
        Language("id", "Indonesian"),
        Language("it", "Italian"),
        Language("ja", "Japanese"),
        Language("kn", "Kannada"),
        Language("kk", "Kazakh"),
        Language("ko", "Korean"),
        Language("lv", "Latvian"),
        Language("lt", "Lithuanian"),
        Language("mk", "Macedonian"),
        Language("ms", "Malay"),
        Language("mt", "Maltese"),
        Language("mr", "Marathi"),
        Language("mi", "Maori"),
        Language("ne", "Nepali"),
        Language("no", "Norwegian"),
        Language("fa", "Persian"),
        Language("pl", "Polish"),
        Language("pt", "Portuguese"),
        Language("ro", "Romanian"),
        Language("ru", "Russian"),
        Language("sr", "Serbian"),
        Language("sk", "Slovak"),
        Language("sl", "Slovenian"),
        Language("es", "Spanish"),
        Language("sw", "Swahili"),
        Language("sv", "Swedish"),
        Language("tl", "Tagalog"),
        Language("ta", "Tamil"),
        Language("th", "Thai"),
        Language("tr", "Turkish"),
        Language("uk", "Ukrainian"),
        Language("ur", "Urdu"),
        Language("vi", "Vietnamese"),
        Language("cy", "Welsh"),
    )

    /** The label of [code]; unknown codes show as Auto-detect, like desktop `label_of`. */
    fun labelOf(code: String): String = all.firstOrNull { it.code == code }?.label ?: all.first().label

    fun isKnown(code: String): Boolean = all.any { it.code == code }

    /** The language hint for the core / STT: null for "auto" (the language parameter is omitted). */
    fun hintFor(code: String): String? = code.takeIf { it != AUTO && it.isNotBlank() }
}
