package com.opentalk.android.engine

import com.opentalk.android.model.OtConfig
import com.opentalk.android.model.PcmAudio
import com.opentalk.android.model.RetryInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class RetrySlotTest {
    private var cfg = OtConfig()
    private val gate = PrivacyGate({ cfg })
    private val slot = RetrySlot()

    private fun held(id: Long?, discarded: Boolean = false) =
        HeldAudio(PcmAudio(ShortArray(160)), 1_000, id, discarded, gate.ticket())

    @Test
    fun `starts empty`() {
        assertNull(slot.info.value)
        assertNull(slot.take())
        assertNull(slot.peek())
    }

    @Test
    fun `info mirrors the entry id and the discard flag`() {
        slot.put(held(42))
        assertEquals(RetryInfo(42, false), slot.info.value)
        slot.put(held(43, discarded = true))
        assertEquals("a newer failure replaces the older one", RetryInfo(43, true), slot.info.value)
        slot.put(held(null))
        assertEquals(RetryInfo(null, false), slot.info.value)
    }

    @Test
    fun `take removes the audio exactly once`() {
        val h = held(7)
        slot.put(h)
        assertSame(h, slot.peek())
        assertSame(h, slot.take())
        assertNull(slot.info.value)
        assertNull(slot.take())
    }

    @Test
    fun `clear empties the slot`() {
        slot.put(held(7))
        slot.clear()
        assertNull(slot.info.value)
        assertNull(slot.peek())
    }

    @Test
    fun `a revoked privacy ticket empties the slot`() {
        slot.put(held(7))
        cfg = OtConfig(keepFailedAudio = false)
        assertNull("the audio may no longer be kept", slot.peek())
        assertNull(slot.info.value)
        cfg = OtConfig(keepFailedAudio = true)
        slot.put(held(8))
        assertNotNull(slot.peek())
        cfg = OtConfig(keepFailedAudio = false)
        assertNull(slot.take())
        assertNull(slot.info.value)
    }
}
