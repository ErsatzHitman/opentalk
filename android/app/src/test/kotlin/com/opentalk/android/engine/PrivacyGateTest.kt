package com.opentalk.android.engine

import com.opentalk.android.api.HistoryStore
import com.opentalk.android.model.HistoryEntry
import com.opentalk.android.model.OtConfig
import com.opentalk.android.testing.FakeHistoryStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PrivacyGateTest {
    private var cfg = OtConfig()
    private var clears = 0L
    private val gate = PrivacyGate({ cfg }) { clears }
    private val store = FakeHistoryStore()
    private var nextId = 0L

    private fun entry() = HistoryEntry(id = ++nextId, ts = nextId, text = "t$nextId")
    private suspend fun PrivacyGate.Ticket.write(): Boolean = append(store, entry())
    private suspend fun rows() = store.load().size

    @Test
    fun `a fresh ticket may write history and keep audio`() = runTest {
        val ticket = gate.ticket()
        assertTrue(ticket.write())
        assertEquals(1, rows())
        assertTrue(ticket.keepsAudio())
    }

    @Test
    fun `revocation invalidates old tickets even after the setting is turned back on`() = runTest {
        val old = gate.ticket()
        gate.update(OtConfig(historyEnabled = false, keepFailedAudio = false))
        gate.update(OtConfig(historyEnabled = true, keepFailedAudio = true))
        assertFalse(old.write())
        assertEquals(0, rows())
        assertFalse(old.keepsAudio())

        val fresh = gate.ticket()
        assertTrue(fresh.write())
        assertEquals(1, rows())
        assertTrue(fresh.keepsAudio())
    }

    @Test
    fun `the gate follows the live config even before update is called`() = runTest {
        val old = gate.ticket()
        cfg = OtConfig(historyEnabled = false)
        assertFalse("history was switched off", old.write())
        cfg = OtConfig(historyEnabled = true)
        assertFalse("turning it back on does not revive the old ticket", old.write())
        assertEquals(0, rows())
        assertTrue(gate.ticket().write())
    }

    @Test
    fun `audio and history are independent`() = runTest {
        val ticket = gate.ticket()
        gate.update(OtConfig(keepFailedAudio = false))
        assertTrue("history still allowed", ticket.write())
        assertFalse(ticket.keepsAudio())
    }

    @Test
    fun `a ticket issued while history is off never writes`() = runTest {
        cfg = OtConfig(historyEnabled = false)
        val ticket = gate.ticket()
        cfg = OtConfig(historyEnabled = true)
        assertFalse(ticket.write())
        assertEquals(0, rows())
    }

    @Test
    fun `a clear done through the store invalidates older tickets and leaves the audio setting alone`() = runTest {
        val old = gate.ticket()
        clears++
        assertFalse(old.write())
        assertEquals(0, rows())
        assertTrue("a clear does not alter the audio setting", old.keepsAudio())
        assertTrue(gate.ticket().write())
    }

    @Test
    fun `revocation waits for a write that already started`() = runTest {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val slow = object : HistoryStore by store {
            override suspend fun append(entry: HistoryEntry) {
                started.complete(Unit)
                release.await()
                store.append(entry)
            }
        }
        val ticket = gate.ticket()
        val writer = launch { ticket.append(slow, entry()) }
        runCurrent()
        assertTrue(started.isCompleted)
        var revoked = false
        cfg = OtConfig(historyEnabled = false)
        val revoker = launch {
            gate.update(cfg)
            revoked = true
        }
        runCurrent()
        assertFalse("revocation cannot be acknowledged while an append is active", revoked)
        release.complete(Unit)
        writer.join()
        revoker.join()
        assertTrue(revoked)
        assertEquals(1, rows())
        assertFalse(gate.ticket().write())
    }

    @Test
    fun `a clear that lands between the ticket check and the store write cannot leave the row behind`() = runTest {
        val dir = java.nio.file.Files.createTempDirectory("gate").toFile()
        try {
            val jsonl = com.opentalk.android.data.JsonlHistoryStore(dir)
            val g = PrivacyGate({ cfg }) { jsonl.clearEpoch }
            val old = g.ticket()
            jsonl.clear()
            assertFalse(old.append(jsonl, HistoryEntry(id = 5, ts = 5, text = "stale")))
            assertTrue(jsonl.load().isEmpty())
            assertTrue(g.ticket().append(jsonl, HistoryEntry(id = 6, ts = 6, text = "fresh")))
            assertTrue(jsonl.load().single().text == "fresh")
        } finally {
            dir.deleteRecursively()
        }
    }
}
