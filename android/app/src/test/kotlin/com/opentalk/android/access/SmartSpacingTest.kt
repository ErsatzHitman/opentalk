package com.opentalk.android.access

import org.junit.Assert.assertEquals
import org.junit.Test

/** Port of the smart-spacing tests of the desktop app in Rust (`daemon/paste.rs`). */
class SmartSpacingTest {
    @Test
    fun latinGetsOneTrailingSpace() {
        assertEquals("hello ", SmartSpacing.apply("hello"))
        assertEquals("Hello, world. ", SmartSpacing.apply("Hello, world."))
        assertEquals("café ", SmartSpacing.apply("café"))
    }

    @Test
    fun hangulKeepsTheSpace() {
        assertEquals("한국어 ", SmartSpacing.apply("한국어"))
    }

    @Test
    fun emptyStaysEmpty() {
        assertEquals("", SmartSpacing.apply(""))
    }

    @Test
    fun existingWhitespaceIsLeftAlone() {
        for (s in listOf("hi ", "hi\n", "hi\t", " ", "hi ", "hi　", "hi ", "hi ")) {
            assertEquals(s, SmartSpacing.apply(s))
        }
    }

    @Test
    fun unspacedScriptsAreLeftAlone() {
        val samples = listOf(
            "你好", // Han
            "こんにちは", // hiragana
            "カタカナ", // katakana
            "コーヒー", // ends with the prolonged sound mark U+30FC
            "・", // katakana middle dot
            "你好。", // CJK full stop
            "ＡＢ", // fullwidth Latin
            "！", // fullwidth exclamation
            "ｶﾅ", // halfwidth katakana
            "𠀋", // Han extension B (surrogate pair)
        )
        for (s in samples) assertEquals(s, SmartSpacing.apply(s))
    }

    @Test
    fun onlyTheLastCodePointDecides() {
        assertEquals("你好 ok ", SmartSpacing.apply("你好 ok"))
        assertEquals("ok 你好", SmartSpacing.apply("ok 你好"))
    }

    @Test
    fun emojiAtTheEndStillGetsASpace() {
        assertEquals("hi 😀 ", SmartSpacing.apply("hi 😀"))
    }
}
