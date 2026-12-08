package com.opentalk.android.stt

import java.util.Locale

/**
 * base_lang, split_terms, join_prompt, percent_encode, prompt_limit (Package 2). Pure JVM ports of the helpers in
 * desktop `stt/providers/mod.rs`; lengths count Unicode code points like the Rust `chars()`.
 */
object SttPrompt {
    /** Groq rejects prompts over 896 characters; 890 leaves margin. */
    const val GROQ_PROMPT_CHARS = 890

    /** Whisper-family decoders read at most 223 prompt tokens; 900 characters only bounds the request. */
    const val WHISPER_PROMPT_CHARS = 900

    /** gpt-4o-transcribe family: a guard against absurd lists. */
    const val TRANSCRIBE_PROMPT_CHARS = 8000

    /** OpenAI accepts exactly 65,536 characters of overflow prompt for gpt-transcribe. */
    const val TRANSCRIPTION_OVERFLOW_PROMPT_CHARS = 65_536

    /** `en-US` / `zh_CN` becomes `en` / `zh`. */
    fun baseLang(lang: String): String = lang.split('-', '_').first().trim().lowercase(Locale.ROOT)

    /** The language to send, or null for blank / "auto". */
    fun languageOrNull(lang: String?): String? = lang?.trim()?.takeIf { it.isNotEmpty() && !it.equals("auto", ignoreCase = true) }

    /** Hints as individual terms: split on `,` `\r` `\n`, `<` `>` removed, trimmed, empties dropped. */
    fun splitTerms(hints: List<String>): List<String> =
        hints.flatMap { it.split(',', '\r', '\n') }
            .map { it.replace("<", "").replace(">", "").trim() }
            .filter { it.isNotEmpty() }

    /** The hints joined with ", ", cut at the last comma inside [maxChars] so no entry is sent half-spelled. */
    fun joinPrompt(hints: List<String>, maxChars: Int): String =
        trimPrompt(hints.map { it.trim() }.filter { it.isNotEmpty() }.joinToString(", "), maxChars)

    /** Cuts [prompt] to [maxChars] code points at the last comma inside the budget, else a hard cut. */
    fun trimPrompt(prompt: String, maxChars: Int): String {
        if (maxChars < 0 || prompt.codePointCount(0, prompt.length) <= maxChars) return prompt
        val head = prompt.substring(0, prompt.offsetByCodePoints(0, maxChars))
        val comma = head.lastIndexOf(',')
        return if (comma > 0) head.substring(0, comma) else head
    }

    /** Keeps ASCII alphanumerics and `-_.!~*'()`; every other UTF-8 byte becomes an uppercase `%XX`. */
    fun percentEncode(s: String): String {
        val out = StringBuilder(s.length)
        for (b in s.toByteArray(Charsets.UTF_8)) {
            val c = b.toInt() and 0xFF
            val ch = c.toChar()
            if ((ch in 'a'..'z') || (ch in 'A'..'Z') || (ch in '0'..'9') || ch in "-_.!~*'()") {
                out.append(ch)
            } else {
                out.append('%').append(HEX[c shr 4]).append(HEX[c and 0xF])
            }
        }
        return out.toString()
    }

    /** Prompt budget by endpoint and model. */
    fun promptLimit(isGroq: Boolean, model: String): Int {
        val m = model.trim().lowercase(Locale.ROOT)
        return when {
            isGroq -> GROQ_PROMPT_CHARS
            m.startsWith("gpt-4o") -> TRANSCRIBE_PROMPT_CHARS
            m == "gpt-transcribe" -> TRANSCRIPTION_OVERFLOW_PROMPT_CHARS
            else -> WHISPER_PROMPT_CHARS
        }
    }

    /** Each hint trimmed and cut to [maxChars] code points; empties dropped; at most [maxTerms]. */
    fun keyterms(hints: List<String>, maxChars: Int = 50, maxTerms: Int = 100): List<String> =
        hints.map { cutCodePoints(it.trim(), maxChars) }.filter { it.isNotEmpty() }.take(maxTerms)

    private fun cutCodePoints(s: String, max: Int): String =
        if (s.codePointCount(0, s.length) <= max) s else s.substring(0, s.offsetByCodePoints(0, max))

    private const val HEX = "0123456789ABCDEF"
}
