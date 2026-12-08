package com.opentalk.android.testing

import com.opentalk.android.NativeApi
import com.opentalk.android.api.CoreException
import com.opentalk.android.model.HistoryEntry
import com.opentalk.android.model.OtConfig
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** The shared fakes are frozen API for every package, so they get a few tests of their own. */
class FakesTest {
    @Test
    fun fakeSecretStoreTrimsRemovesOnEmptyAndMasks() {
        val s = FakeSecretStore()
        s.set("openai", "  sk-abcdefghijkl1234 ")
        assertEquals("sk-abcdefghijkl1234", s.get("openai"))
        assertEquals("sk-...1234", s.mask(s.get("openai")!!))
        assertEquals("\u2022\u2022\u2022", s.mask("abc"))
        s.set("openai", "   ")
        assertFalse(s.has("openai"))
    }

    @Test
    fun fakeNativeApiRecordsCallsAndAnswersCannedEnvelopes() {
        val api: NativeApi = FakeNativeApi().also { it.replies["version"] = it.ok("\"0.1.0\"") }
        assertEquals("""{"ok":true,"value":"0.1.0"}""", api.version())
        assertTrue(api.registries().startsWith("""{"ok":false"""))
    }

    @Test
    fun fakeTextCorePassesThroughAndCanFail() {
        val core = FakeTextCore()
        assertEquals("hi", core.cleanup("hi", OtConfig(), null, null))
        assertEquals(2, core.dictAddWords(listOf("a"), "B, b, c").added)
        core.failWith = CoreException("down")
        try {
            core.cleanup("x", OtConfig(), null, null)
            fail("expected CoreException")
        } catch (e: CoreException) {
            assertEquals("down", e.message)
        }
    }

    @Test
    fun fakeHistoryStoreOrdersNewestFirst() = runBlocking {
        val h = FakeHistoryStore()
        h.append(HistoryEntry(id = 1, ts = 10, text = "old"))
        h.append(HistoryEntry(id = 2, ts = 20, text = "new"))
        assertEquals(listOf(2L, 1L), h.load().map { it.id })
        assertEquals(1L, h.search("old", includeDiscarded = false).single().id)
        assertNull(h.find(99))
    }

    @Test
    fun fakeConfigRepositoryCountsWrites() = runBlocking {
        val repo = FakeConfigRepository()
        repo.update { it.copy(theme = "dark") }
        assertEquals("dark", repo.snapshot().theme)
        assertEquals(1, repo.updates)
    }

    @Test
    fun fakeClockAdvances() {
        val c = FakeClock(1_000)
        c.advance(500)
        assertEquals(1_500L, c.nowMs())
    }
}
