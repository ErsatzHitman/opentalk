package com.opentalk.android.engine

import com.opentalk.android.model.OtConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PrivacyGateTest {
    private var cfg = OtConfig()
    private var clears = 0L
    private val gate = PrivacyGate({ cfg }) { clears }

    @Test
    fun `a fresh ticket may write history and keep audio`() = runTest {
        val ticket = gate.ticket()
        var wrote = false
        assertTrue(ticket.append { wrote = true })
        assertTrue(wrote)
        assertTrue(ticket.keepsAudio())
    }

    @Test
    fun `revocation invalidates old tickets even after the setting is turned back on`() = runTest {
        val old = gate.ticket()
        gate.update(OtConfig(historyEnabled = false, keepFailedAudio = false))
        gate.update(OtConfig(historyEnabled = true, keepFailedAudio = true))
        var wrote = false
        assertFalse(old.append { wrote = true })
        assertFalse(wrote)
        assertFalse(old.keepsAudio())

        val fresh = gate.ticket()
        assertTrue(fresh.append { wrote = true })
        assertTrue(wrote)
        assertTrue(fresh.keepsAudio())
    }

    @Test
    fun `the gate follows the live config even before update is called`() = runTest {
        val old = gate.ticket()
        cfg = OtConfig(historyEnabled = false)
        assertFalse("history was switched off", old.append { error("must not write") })
        cfg = OtConfig(historyEnabled = true)
        assertFalse("turning it back on does not revive the old ticket", old.append { error("must not write") })
        assertTrue(gate.ticket().append { })
    }

    @Test
    fun `audio and history are independent`() = runTest {
        val ticket = gate.ticket()
        gate.update(OtConfig(keepFailedAudio = false))
        assertTrue("history still allowed", ticket.append { })
        assertFalse(ticket.keepsAudio())
    }

    @Test
    fun `a ticket issued while history is off never writes`() = runTest {
        cfg = OtConfig(historyEnabled = false)
        val ticket = gate.ticket()
        cfg = OtConfig(historyEnabled = true)
        assertFalse(ticket.append { error("must not write") })
    }

    @Test
    fun `clearing the history stops in flight jobs from repopulating it`() = runTest {
        val old = gate.ticket()
        var cleared = false
        gate.clearHistory { cleared = true }
        assertTrue(cleared)
        assertFalse(old.append { error("must not write after a clear") })
        assertTrue("clearing does not alter the audio setting", old.keepsAudio())
        assertTrue(gate.ticket().append { })
    }

    @Test
    fun `a clear done behind the gate through the store invalidates older tickets`() = runTest {
        val old = gate.ticket()
        clears++
        assertFalse(old.append { error("must not write") })
        assertTrue(gate.ticket().append { })
    }

    @Test
    fun `revocation waits for a write that already started`() = runTest {
        val ticket = gate.ticket()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val writer = launch { ticket.append { started.complete(Unit); release.await() } }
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
        assertFalse(gate.ticket().append { error("history disabled") })
    }

    @Test
    fun `a clear that lands between the ticket check and the store write cannot leave the row behind`() = runTest {
        val dir = java.nio.file.Files.createTempDirectory("gate").toFile()
        try {
            val store = com.opentalk.android.data.JsonlHistoryStore(dir)
            val g = PrivacyGate({ cfg }) { store.clearEpoch }
            val old = g.ticket()
            store.clear()
            assertFalse(old.append(store, com.opentalk.android.model.HistoryEntry(id = 5, ts = 5, text = "stale")))
            assertTrue(store.load().isEmpty())
            assertTrue(g.ticket().append(store, com.opentalk.android.model.HistoryEntry(id = 6, ts = 6, text = "fresh")))
            assertTrue(store.load().single().text == "fresh")
        } finally {
            dir.deleteRecursively()
        }
    }
}
