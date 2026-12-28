package com.opentalk.android.ui.prefs

import com.opentalk.android.testing.Fixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LanguagesTest {
    @Test
    fun theTableIsTheDesktopTableOfSixtyOneEntries() {
        assertEquals(61, Languages.all.size)
        assertEquals(Language("auto", "Auto-detect"), Languages.all.first())
        assertEquals(Language("cy", "Welsh"), Languages.all.last())
        assertEquals("every code is unique", Languages.all.size, Languages.all.map { it.code }.toSet().size)
    }

    @Test
    fun itMatchesTheDesktopTableLineForLine() {
        val rows = Fixtures.testdata("languages.tsv").trimEnd().lines().map { line ->
            val (code, label) = line.split('\t')
            Language(code, label)
        }
        assertEquals(rows, Languages.all)
    }

    @Test
    fun labelOfFallsBackToAutoDetect() {
        assertEquals("German", Languages.labelOf("de"))
        assertEquals("English (UK)", Languages.labelOf("en-GB"))
        assertEquals("Auto-detect", Languages.labelOf("xx"))
        assertTrue(Languages.isKnown("zh-CN"))
        assertFalse(Languages.isKnown("xx"))
    }

    @Test
    fun hintForOmitsAuto() {
        assertNull(Languages.hintFor("auto"))
        assertNull(Languages.hintFor(""))
        assertEquals("fr", Languages.hintFor("fr"))
    }
}
