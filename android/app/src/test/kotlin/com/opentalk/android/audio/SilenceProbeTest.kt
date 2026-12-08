package com.opentalk.android.audio

import com.opentalk.android.audio.SilenceProbe.State
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Test

class SilenceProbeTest {
    private val probeSamples = 4_800 // 300 ms at 16 kHz

    @Test
    fun `the probe window is 300 ms`() {
        assertEquals(4_800, SilenceProbe().let { p -> p.push(ShortArray(4_799), 4_799); p.push(ShortArray(1), 1); p.inspected })
    }

    @Test
    fun `300 ms of exact zeros is silenced, less is still pending`() {
        val p = SilenceProbe()
        assertEquals(State.PENDING, p.push(ShortArray(320), 320))
        var s = State.PENDING
        repeat(14) { s = p.push(ShortArray(320), 320) } // 15 chunks = 4800 samples
        assertEquals(State.SILENCED, s)
        assertEquals(State.SILENCED, p.push(ShortArray(320) { 5 }, 320)) // sticky
    }

    @Test
    fun `a single LSB of noise proves the stream is live`() {
        val p = SilenceProbe()
        p.push(ShortArray(320), 320)
        val frame = ShortArray(320)
        frame[200] = 1
        assertEquals(State.AUDIO, p.push(frame, 320))
        repeat(40) { assertEquals(State.AUDIO, p.push(ShortArray(320), 320)) } // zeros afterwards do not flip it
    }

    @Test
    fun `negative single LSB counts too`() {
        val p = SilenceProbe()
        assertEquals(State.AUDIO, p.push(shortArrayOf(0, 0, -1, 0), 4))
    }

    @Test
    fun `speech is audio at once`() {
        val p = SilenceProbe()
        val tone = ShortArray(320) { (8000 * sin(2 * PI * 220 * it / 16_000)).toInt().toShort() }
        assertEquals(State.AUDIO, p.push(tone, 320))
    }

    @Test
    fun `only the first count samples of a frame are inspected`() {
        val p = SilenceProbe()
        val frame = ShortArray(320)
        frame[319] = 7
        assertEquals(State.PENDING, p.push(frame, 100))
        assertEquals(State.AUDIO, p.push(frame, 320))
    }

    @Test
    fun `client silenced gives silenced while pending, but never after audio was seen`() {
        val a = SilenceProbe()
        a.push(ShortArray(160), 160)
        assertEquals(State.SILENCED, a.markClientSilenced())
        val b = SilenceProbe()
        b.push(shortArrayOf(3), 1)
        assertEquals(State.AUDIO, b.markClientSilenced())
    }

    @Test
    fun `custom window`() {
        val p = SilenceProbe(probeSamples = 10)
        assertEquals(State.SILENCED, p.push(ShortArray(10), 10))
        assertEquals(probeSamples, 4_800)
    }
}
