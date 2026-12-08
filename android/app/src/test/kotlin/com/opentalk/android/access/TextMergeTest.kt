package com.opentalk.android.access

import org.junit.Assert.assertEquals
import org.junit.Test

class TextMergeTest {
    private val pair = "😀" // one emoji, two UTF-16 units

    @Test
    fun emptyFieldInsertsAtZero() {
        val range = TextMerge.normalizeSelection("", -1, -1)
        assertEquals(TextMerge.Range(0, 0), range)
        val merged = TextMerge.merge("", range, "hello ")
        assertEquals("hello ", merged.text)
        assertEquals(6, merged.caret)
    }

    @Test
    fun noSelectionMeansAppendAtTheEnd() {
        val range = TextMerge.normalizeSelection("abc", -1, -1)
        assertEquals(TextMerge.Range(3, 3), range)
        assertEquals("abcX", TextMerge.merge("abc", range, "X").text)
    }

    @Test
    fun caretInTheMiddleInserts() {
        val range = TextMerge.normalizeSelection("abcdef", 3, 3)
        val merged = TextMerge.merge("abcdef", range, "XY")
        assertEquals("abcXYdef", merged.text)
        assertEquals(5, merged.caret)
    }

    @Test
    fun selectionIsReplaced() {
        val range = TextMerge.normalizeSelection("abcdef", 1, 4)
        val merged = TextMerge.merge("abcdef", range, "-")
        assertEquals("a-ef", merged.text)
        assertEquals(2, merged.caret)
    }

    @Test
    fun reversedSelectionIsSwapped() {
        assertEquals(TextMerge.Range(1, 4), TextMerge.normalizeSelection("abcdef", 4, 1))
        assertEquals("a-ef", TextMerge.merge("abcdef", TextMerge.normalizeSelection("abcdef", 4, 1), "-").text)
    }

    @Test
    fun halfNegativeEndFallsBackToTheTextEnd() {
        assertEquals(TextMerge.Range(2, 6), TextMerge.normalizeSelection("abcdef", 2, -1))
    }

    @Test
    fun outOfRangeIndexesAreClamped() {
        assertEquals(TextMerge.Range(3, 3), TextMerge.normalizeSelection("abc", 99, 42))
        assertEquals(TextMerge.Range(0, 3), TextMerge.normalizeSelection("abc", 0, 42))
    }

    @Test
    fun hintTextIsNotContent() {
        // The inserter hands "" in while a hint is showing; the merge is then just the dictation.
        val merged = TextMerge.merge("", TextMerge.normalizeSelection("", 0, 0), "hi ")
        assertEquals("hi ", merged.text)
    }

    @Test
    fun surrogatePairIsNeverSplit() {
        val text = "a${pair}b" // a=0, pair=1..2, b=3
        assertEquals(1, TextMerge.snapToBoundary(text, 2))
        assertEquals(TextMerge.Range(1, 1), TextMerge.normalizeSelection(text, 2, 2))
        assertEquals(TextMerge.Range(1, 3), TextMerge.normalizeSelection(text, 2, 3))
        val merged = TextMerge.merge(text, TextMerge.normalizeSelection(text, 2, 2), "X")
        assertEquals("aX${pair}b", merged.text)
    }

    @Test
    fun boundaryIndexesAreUntouched() {
        val text = "a${pair}b"
        for (i in listOf(0, 1, 3, 4)) assertEquals(i, TextMerge.snapToBoundary(text, i))
    }

    @Test
    fun lonelySurrogatesAreUntouched() {
        assertEquals(1, TextMerge.snapToBoundary("a\ude00b", 1)) // lone low surrogate has no high one before it
        assertEquals(2, TextMerge.snapToBoundary("a\ud83db", 2))
    }

    @Test
    fun caretCountsUtf16Units() {
        val merged = TextMerge.merge("ab", TextMerge.Range(1, 1), pair)
        assertEquals("a${pair}b", merged.text)
        assertEquals(3, merged.caret)
    }
}
