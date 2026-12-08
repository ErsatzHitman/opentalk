package com.opentalk.android.data

import com.opentalk.android.model.HistoryEntry
import com.opentalk.android.model.HistoryStatus
import com.opentalk.android.testing.Fixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryQueryTest {
    private fun entry(id: Long, ts: Long, text: String, status: HistoryStatus = HistoryStatus.OK) =
        HistoryEntry(id = id, ts = ts, text = text, raw = "raw $text", status = status)

    @Test
    fun `query words are lower cased and split on any whitespace`() {
        assertEquals(listOf("report", "priya"), HistoryQuery.queryWords("  Report \t PRIYA\n"))
        assertTrue(HistoryQuery.queryWords("   ").isEmpty())
    }

    @Test
    fun `filter hides discarded and matches all words`() {
        val es = listOf(
            entry(3, 3, "Send the report to Priya").copy(appName = "Outlook"),
            entry(2, 2, "discarded noise", HistoryStatus.DISCARDED),
            entry(1, 1, "Buy milk", HistoryStatus.FAILED),
        )
        assertEquals(listOf(0, 2), HistoryQuery.visible(es, "", false))
        assertEquals(listOf(0, 1, 2), HistoryQuery.visible(es, "", true))
        assertEquals(listOf(0), HistoryQuery.visible(es, "report priya", false))
        assertEquals(listOf(0), HistoryQuery.visible(es, "OUTLOOK", false))
        assertEquals("raw transcript is searchable", listOf(2), HistoryQuery.visible(es, "raw buy", false))
        assertTrue(HistoryQuery.visible(es, "zzz", true).isEmpty())
    }

    @Test
    fun `matches covers text raw original app provider model and error`() {
        val e = HistoryEntry(
            text = "final", raw = "spoken", original = "before rewrite", appName = "Notes", provider = "groq",
            model = "whisper-large", error = "Timed out",
        )
        for (word in listOf("final", "spoken", "rewrite", "notes", "groq", "whisper", "timed")) {
            assertTrue(word, HistoryQuery.matches(e, listOf(word)))
        }
        assertFalse(HistoryQuery.matches(e, listOf("final", "absent")))
        assertTrue("no words match everything", HistoryQuery.matches(e, emptyList()))
    }

    @Test
    fun `stats only count successful rows`() {
        val es = listOf(
            entry(1, 1, "one two three").copy(latencyMs = 800),
            entry(2, 2, "four five").copy(latencyMs = 1200),
            entry(3, 3, "ignored words here", HistoryStatus.FAILED),
            entry(4, 4, "discarded words", HistoryStatus.DISCARDED),
        )
        assertEquals(HistoryStats(dictations = 2, failed = 1, words = 5, avgLatencyMs = 1000), HistoryQuery.stats(es))
        assertEquals(HistoryStats(0, 0, 0, null), HistoryQuery.stats(emptyList()))
        assertNull("rows without a latency do not count", HistoryQuery.stats(listOf(entry(1, 1, "a"))).avgLatencyMs)
    }

    @Test
    fun `stats line reads naturally`() {
        assertEquals("1 dictation · 1 word", HistoryQuery.statsLine(HistoryStats(1, 0, 1, null)))
        assertEquals(
            "1,204 dictations · 15,300 words · avg 1.2 s · 2 failed",
            HistoryQuery.statsLine(HistoryStats(1204, 2, 15_300, 1200)),
        )
        assertEquals("0 dictations · 0 words", HistoryQuery.statsLine(HistoryStats(0, 0, 0, null)))
    }

    @Test
    fun `number formatting matches the desktop`() {
        assertEquals("0", HistoryQuery.thousands(0))
        assertEquals("999", HistoryQuery.thousands(999))
        assertEquals("1,234", HistoryQuery.thousands(1234))
        assertEquals("1,234,567", HistoryQuery.thousands(1_234_567))
        assertEquals("840 ms", HistoryQuery.formatLatency(840))
        assertEquals("1.5 s", HistoryQuery.formatLatency(1500))
        assertEquals("12 s", HistoryQuery.formatLatency(12_000))
        assertEquals("1.0 s", HistoryQuery.formatLatency(1000))
        assertEquals("9.9 s", HistoryQuery.formatLatency(9_949))
    }

    @Test
    fun `latency rounds half to even on exact values like rust`() {
        assertEquals("1.2 s", HistoryQuery.formatLatency(1250))
        assertEquals("1.8 s", HistoryQuery.formatLatency(1750))
        assertEquals("10 s", HistoryQuery.formatLatency(10_500))
        assertEquals("12 s", HistoryQuery.formatLatency(11_500))
    }

    @Test
    fun `word count splits on whitespace`() {
        assertEquals(0, HistoryQuery.wordCount("   "))
        assertEquals(3, HistoryQuery.wordCount(" one  two\nthree "))
    }

    @Test
    fun `meta line skips empty parts and names the provider from the registry`() {
        val reg = Fixtures.registries()
        assertEquals("", HistoryQuery.metaLine(HistoryEntry(), reg))
        assertEquals(
            "OpenAI · whisper-1 · 640 ms",
            HistoryQuery.metaLine(HistoryEntry(provider = "openai", model = "whisper-1", latencyMs = 640), reg),
        )
        assertEquals("weird · whisper-1", HistoryQuery.metaLine(HistoryEntry(provider = "weird", model = "whisper-1"), reg))
        assertEquals("OpenAI", HistoryQuery.metaLine(HistoryEntry(provider = "OPENAI"), reg))
        assertEquals("local · base.en", HistoryQuery.metaLine(HistoryEntry(provider = "local", model = "base.en"), reg))
    }
}
