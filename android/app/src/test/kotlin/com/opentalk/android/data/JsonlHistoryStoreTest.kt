package com.opentalk.android.data

import com.opentalk.android.model.HistoryEntry
import com.opentalk.android.model.HistoryStatus
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class JsonlHistoryStoreTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private var now = 1_700_000_000_000L
    private val file get() = File(tmp.root, "history.jsonl")
    private fun store() = JsonlHistoryStore(tmp.root) { now }

    private fun entry(id: Long, ts: Long, text: String, status: HistoryStatus = HistoryStatus.OK) =
        HistoryEntry(id = id, ts = ts, text = text, raw = "raw $text", provider = "groq", status = status)

    @Test
    fun `append and load newest first`() = runBlocking {
        val s = store()
        s.append(entry(1, 100, "first"))
        s.append(entry(2, 300, "third"))
        s.append(entry(3, 200, "second"))
        assertEquals(listOf("third", "second", "first"), s.load().map { it.text })
        assertEquals(listOf("third", "second"), s.load(2).map { it.text })
        assertTrue(s.load(0).isEmpty())
    }

    @Test
    fun `equal timestamps order by id descending`() = runBlocking {
        val s = store()
        s.append(entry(5, 100, "a"))
        s.append(entry(7, 100, "c"))
        s.append(entry(6, 100, "b"))
        assertEquals(listOf("c", "b", "a"), s.load().map { it.text })
    }

    @Test
    fun `all fields round trip`() = runBlocking {
        val full = HistoryEntry(
            id = 9, ts = 1234, text = "Hello, world.", raw = "hello world", status = HistoryStatus.FAILED,
            error = "Timed out", appName = "Notes", appExe = "com.example.notes", appPath = "/x", provider = "openai",
            model = "whisper-1", durationMs = 1500, latencyMs = 900, aiCleaned = true, cleanupFailed = true,
            rewritten = true, original = "hello world raw",
        )
        store().append(full)
        assertEquals(full, store().load().single())
        assertEquals(full, store().find(9))
    }

    @Test
    fun `status is stored lower case like the desktop`() = runBlocking {
        val s = store()
        s.append(entry(1, 1, "a", HistoryStatus.DISCARDED))
        assertTrue(file.readText().contains("\"status\":\"discarded\""))
        assertEquals(HistoryStatus.DISCARDED, s.load().single().status)
    }

    @Test
    fun `missing file loads empty`() = runBlocking {
        val s = store()
        assertTrue(s.load().isEmpty())
        assertTrue(s.recentOk(3).isEmpty())
        assertNull(s.find(1))
        s.delete(1)
        s.prune(30)
        s.clear()
    }

    @Test
    fun `unknown and missing fields are tolerated`() = runBlocking {
        file.writeText("{\"id\":4,\"ts\":8,\"text\":\"hi\",\"future_key\":{\"a\":1},\"status\":\"weird\"}\n{\"id\":5}\n")
        val all = store().load()
        assertEquals(2, all.size)
        assertEquals("hi", all.single { it.id == 4L }.text)
        assertEquals("an unknown status falls back to the default", HistoryStatus.OK, all.single { it.id == 4L }.status)
        assertEquals("", all.single { it.id == 5L }.text)
    }

    @Test
    fun `corrupt lines are skipped and a BOM and CRLF are tolerated`() = runBlocking {
        file.writeBytes(
            ("${Char(0xFEFF)}{\"id\":1,\"ts\":1,\"text\":\"bom\"}\r\n" +
                "this is not json\n" +
                "\n   \n" +
                "{\"id\":2,\"ts\":2,\"text\":\"ok\"}\n").toByteArray(),
        )
        assertEquals(listOf("ok", "bom"), store().load().map { it.text })
    }

    @Test
    fun `a torn tail does not swallow the next append`() = runBlocking {
        file.writeText("{\"id\":1,\"ts\":1,\"text\":\"one\"}\n{\"id\":2,\"ts\":2,\"te") // crash mid line, no newline
        val s = store()
        assertEquals(listOf("one"), s.load().map { it.text })
        s.append(entry(3, 3, "three"))
        assertEquals(listOf("three", "one"), s.load().map { it.text })
        assertEquals("the damage stays on its own line", 3, file.readLines().size)
    }

    @Test
    fun `a last line without a newline still loads`() = runBlocking {
        file.writeText("{\"id\":1,\"ts\":1,\"text\":\"one\"}\n{\"id\":2,\"ts\":2,\"text\":\"two\"}")
        assertEquals(listOf("two", "one"), store().load().map { it.text })
        store().append(entry(3, 3, "three"))
        assertEquals(listOf("three", "two", "one"), store().load().map { it.text })
    }

    @Test
    fun `delete by id preserves the rest and unparseable lines`() = runBlocking {
        val s = store()
        s.append(entry(1, 1, "a"))
        file.appendText("not json from a newer version\n")
        s.append(entry(2, 2, "b"))
        s.append(entry(3, 3, "c"))
        s.delete(2)
        assertEquals(listOf("c", "a"), s.load().map { it.text })
        assertTrue("an unparseable line is preserved verbatim", file.readText().contains("not json from a newer version\n"))
        assertFalse(File(tmp.root, "history.jsonl.tmp").exists())
        s.delete(99) // missing id: no change
        assertEquals(2, s.load().size)
    }

    @Test
    fun `clear removes everything and later appends work`() = runBlocking {
        val s = store()
        s.append(entry(1, 1, "a"))
        val before = s.clearEpoch
        s.clear()
        assertFalse(file.exists())
        assertTrue(s.load().isEmpty())
        assertEquals(before + 1, s.clearEpoch)
        s.append(entry(2, 2, "b"))
        assertEquals(listOf("b"), s.load().map { it.text })
    }

    @Test
    fun `prune by retention days`() = runBlocking {
        val s = store()
        val day = 86_400_000L
        s.append(entry(1, now - 40 * day, "old"))
        s.append(entry(2, now - 10 * day, "recent"))
        s.append(entry(3, now, "today"))
        s.prune(0)
        assertEquals("0 keeps everything", 3, s.load().size)
        s.prune(30)
        assertEquals(listOf("today", "recent"), s.load().map { it.text })
        s.prune(5)
        assertEquals(listOf("today"), s.load().map { it.text })
    }

    @Test
    fun `search uses AND semantics over every field and hides discarded unless asked`() = runBlocking {
        val s = store()
        s.append(entry(1, 1, "Send the report to Priya").copy(appName = "Outlook"))
        s.append(entry(2, 2, "discarded noise", HistoryStatus.DISCARDED))
        s.append(entry(3, 3, "Buy milk", HistoryStatus.FAILED).copy(error = "Timed out"))
        assertEquals(3, s.search("", true).size)
        assertEquals(listOf(3L, 1L), s.search("", false).map { it.id })
        assertEquals(listOf(1L), s.search("report PRIYA", false).map { it.id })
        assertEquals(listOf(1L), s.search("outlook", false).map { it.id })
        assertEquals(listOf(3L), s.search("raw buy", false).map { it.id })
        assertEquals("error text is searchable", listOf(3L), s.search("timed", false).map { it.id })
        assertEquals(listOf(1L, 2L, 3L).reversed(), s.search("groq", true).map { it.id })
        assertTrue(s.search("report milk", true).isEmpty())
        assertEquals(1, s.search("", true, limit = 1).size)
    }

    @Test
    fun `recentOk returns the newest non empty OK rows`() = runBlocking {
        val s = store()
        s.append(entry(1, 100, "first"))
        s.append(entry(2, 200, "second"))
        s.append(entry(3, 300, "", HistoryStatus.FAILED))
        s.append(entry(4, 400, "   "))
        s.append(entry(5, 500, "third"))
        assertEquals(listOf("third", "second"), s.recentOk(2).map { it.text })
        assertEquals(listOf("third", "second", "first"), s.recentOk(10).map { it.text })
        assertTrue(s.recentOk(0).isEmpty())
    }

    @Test
    fun `recentOk on a long file reads the tail and still finds enough rows`() = runBlocking {
        val s = store()
        val padding = " with some padding text to make the line longer".repeat(3)
        for (i in 0 until 1500) s.append(entry(i + 1L, 1000L + i, "dictation number $i$padding"))
        assertTrue(file.length() > 2 * 64 * 1024)
        val got = s.recentOk(2)
        assertTrue(got[0].text.startsWith("dictation number 1499 "))
        assertTrue(got[1].text.startsWith("dictation number 1498 "))
        // more rows than one tail window holds: the window widens
        assertEquals(1500, s.recentOk(5000).size)
        // failures only at the end: the window widens past them
        for (i in 0 until 800) s.append(entry(5000L + i, 5000L + i, "failed", HistoryStatus.FAILED))
        assertTrue(s.recentOk(1).single().text.startsWith("dictation number 1499 "))
    }

    @Test
    fun `find locates an entry by id near the end and far back`() = runBlocking {
        val s = store()
        val padding = " with some padding text to make the line longer".repeat(4)
        for (i in 0 until 2500) s.append(entry(i + 1L, 1000L + i, "dictation number $i$padding"))
        assertTrue(file.length() > 4 * 64 * 1024 * 2)
        assertTrue(s.find(2500)!!.text.startsWith("dictation number 2499 "))
        assertTrue(s.find(1)!!.text.startsWith("dictation number 0 "))
        assertNull(s.find(99_999))
    }

    @Test
    fun `find tolerates a differently formatted line`() = runBlocking {
        file.writeText("{ \"id\" : 42, \"ts\": 1, \"text\": \"spaced\" }\n")
        assertEquals("spaced", store().find(42)?.text)
    }

    @Test
    fun `find locates differently spaced ids beyond the tail window`() = runBlocking {
        val padding = "x".repeat(200)
        val sb = StringBuilder("{ \"id\" : 7 , \"ts\": 1, \"text\": \"old spaced\" }\n")
        for (i in 0 until 3000) sb.append("{\"id\":${1000 + i},\"ts\":${2 + i},\"text\":\"filler $padding\"}\n")
        file.writeText(sb.toString())
        assertTrue(file.length() > 4 * 64 * 1024 * 2)
        assertEquals("old spaced", store().find(7)?.text)
        assertNull("id 70 is not id 7", store().find(70))
    }

    @Test
    fun `appendIfNotCleared refuses once a clear happened after the epoch was read`() = runBlocking {
        val s = store()
        val epoch = s.clearEpoch
        assertTrue(s.appendIfNotCleared(entry(1, now, "kept"), epoch))
        s.clear()
        assertFalse(s.appendIfNotCleared(entry(2, now, "stale"), epoch))
        assertTrue(s.load().isEmpty())
        assertTrue(s.appendIfNotCleared(entry(3, now, "fresh"), s.clearEpoch))
        assertEquals(listOf("fresh"), s.load().map { it.text })
    }

    @Test
    fun `ids are unique and increasing`() = runBlocking {
        val s = store()
        val ids = List(50) { s.nextId() }
        assertEquals(ids.sorted(), ids)
        assertEquals(50, ids.toSet().size)
        assertTrue("an id is at least the clock", ids.first() >= now)
        now += 5
        assertTrue(s.nextId() > ids.last())
    }

    @Test
    fun `explicit ids keep later ones ahead and id zero gets a fresh one`() = runBlocking {
        val s = store()
        s.append(entry(now + 1_000_000, now, "future id"))
        assertTrue(s.nextId() > now + 1_000_000)
        s.append(HistoryEntry(text = "no id", ts = 0))
        val stored = s.load().single { it.text == "no id" }
        assertTrue(stored.id > 0)
        assertEquals("ts defaults to the clock", now, stored.ts)
    }

    @Test
    fun `concurrent appends stay whole`() = runBlocking {
        val s = store()
        (0 until 40).map { i -> async { s.append(entry(s.nextId(), 1000L + i, "text $i")) } }.awaitAll()
        val lines = file.readLines()
        assertEquals(40, lines.size)
        assertEquals(40, s.load().map { it.id }.toSet().size)
        assertTrue(lines.all { it.startsWith("{") && it.endsWith("}") })
    }

    @Test
    fun `changes emits after every mutation`() = runBlocking {
        val s = store()
        val received = launch { withTimeout(5_000) { s.changes.first() } }
        kotlinx.coroutines.yield()
        s.append(entry(1, 1, "a"))
        received.join()
        assertFalse(received.isCancelled)
    }

    @Test
    fun `delete and clear also notify`() = runBlocking {
        val s = store()
        s.append(entry(1, 1, "a"))
        val delete = launch { withTimeout(5_000) { s.changes.first() } }
        kotlinx.coroutines.yield()
        s.delete(1)
        delete.join()
        assertFalse(delete.isCancelled)
        val clear = launch { withTimeout(5_000) { s.changes.first() } }
        kotlinx.coroutines.yield()
        s.clear()
        clear.join()
        assertFalse(clear.isCancelled)
    }
}
