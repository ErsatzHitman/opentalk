package com.opentalk.android.access

/**
 * Port of `apply_smart_spacing` in the desktop app in Rust (`daemon/paste.rs`): append one space unless the text already
 * ends in whitespace or in an unspaced script (Han, kana, CJK punctuation, fullwidth forms). Hangul is NOT exempt, as on
 * desktop (Korean separates words with spaces). Pure.
 */
object SmartSpacing {
    fun apply(text: String): String {
        if (text.isEmpty()) return text
        val last = text.codePointBefore(text.length)
        return if (isWhitespace(last) || isUnspacedScript(last)) text else "$text "
    }

    /** The Unicode `White_Space` property (what Rust `char::is_whitespace` tests); `Character.isWhitespace` misses NBSP and friends. */
    internal fun isWhitespace(cp: Int): Boolean = when (cp) {
        in 0x09..0x0D, 0x20, 0x85, 0xA0, 0x1680, in 0x2000..0x200A, 0x2028, 0x2029, 0x202F, 0x205F, 0x3000 -> true
        else -> false
    }

    /** Mirrors OpenWhispr's `ENDS_WITH_CJK` plus the Common-script katakana marks U+30FB / U+30FC (inside 0x309D..0x30FF). */
    internal fun isUnspacedScript(cp: Int): Boolean = when (cp) {
        in 0x2E80..0x2FDF, // CJK radicals, Kangxi radicals
        in 0x3000..0x303F, // CJK symbols and punctuation
        in 0x3041..0x3096, in 0x309D..0x30FF, // hiragana, katakana
        in 0x3400..0x4DBF, in 0x4E00..0x9FFF, // Han
        in 0x31F0..0x31FF, in 0x32D0..0x32FE, in 0x3300..0x3357, // katakana ext, enclosed, compat
        in 0xF900..0xFAFF, // CJK compatibility ideographs
        in 0xFE10..0xFE1F, in 0xFE30..0xFE4F, // vertical / compatibility forms
        in 0xFF00..0xFF65, // fullwidth forms
        in 0xFF66..0xFF9F, // halfwidth katakana
        in 0x1B000..0x1B16F, // kana supplement / extended
        0x1F200,
        in 0x20000..0x323AF, // Han extensions B..H
        -> true
        else -> false
    }
}
