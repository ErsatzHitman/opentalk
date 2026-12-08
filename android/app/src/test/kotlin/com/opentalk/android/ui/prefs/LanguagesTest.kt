package com.opentalk.android.ui.prefs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LanguagesTest {
    @Test
    fun theTableIsTheDesktopTableOfSixtyOneEntries() {
        assertEquals(61, Languages.all.size)
        assertEquals(Language("auto", "Auto-detect"), Languages.all.first())
        assertEquals(Language("cy", "Welsh"), Languages.all.last())
        assertEquals("every code is unique", Languages.all.size, Languages.all.map { it.code }.toSet().size)
    }

    @Test
    fun itMatchesDesktopSettingsLogicRsLineForLine() {
        val root = System.getProperty("opentalk.repoRoot") ?: return
        val source = File(root, "src/core/settings_logic.rs")
        if (!source.isFile) return // a checkout without the desktop tree
        val desktop = Regex("""^\s+\("([^"]+)", "([^"]+)"\),$""")
        val rows = source.readLines()
            .dropWhile { !it.contains("pub const LANGUAGES") }
            .drop(1)
            .takeWhile { !it.startsWith("];") }
            .mapNotNull { desktop.matchEntire(it)?.destructured?.let { (c, l) -> Language(c, l) } }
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
