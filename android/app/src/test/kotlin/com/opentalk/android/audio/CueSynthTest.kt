package com.opentalk.android.audio

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Tests of the cue synthesis (port of the `sound.rs` tests). */
class CueSynthTest {
    private val rate = CueSynth.SAMPLE_RATE
    private fun at(t: Double) = Math.round(t * rate).toInt()

    /** Frequency estimate from rising zero crossings inside `[from, to)`. */
    private fun zcFreq(s: ShortArray, from: Int, to: Int): Double {
        var first = -1
        var last = 0
        var n = 0
        for (i in maxOf(from, 1) until minOf(to, s.size)) {
            if (s[i - 1] < 0 && s[i] >= 0) {
                if (first < 0) first = i else n++
                last = i
            }
        }
        return n.toDouble() / ((last - first).toDouble() / rate)
    }

    @Test
    fun `start duration is about 220 ms`() {
        assertEquals(220L, CueSynth.startDurationMs)
        assertEquals(0.22, CueSynth.totalSeconds(2), 1e-9)
    }

    @Test
    fun `sample count covers lead, two notes one pitch apart and the tail`() {
        val s = CueSynth.startCue()
        assertEquals(Math.ceil(0.22 * rate).toInt(), s.size)
        assertEquals(s.size, CueSynth.stopCue().size)
        assertEquals(0, CueSynth.synth(FloatArray(0), rate).size)
        assertEquals(0, CueSynth.synth(CueSynth.START_NOTES, 0).size)
        // one note: lead + note + tail
        assertEquals(Math.ceil((0.005 + 0.09 + 0.01) * rate).toInt(), CueSynth.synth(floatArrayOf(440f), rate).size)
    }

    @Test
    fun `peak is at most 0_2 of full scale`() {
        for (cue in listOf(CueSynth.startCue(), CueSynth.stopCue())) {
            val peak = cue.maxOf { abs(it.toInt()) }
            assertTrue("peak $peak", peak <= (0.2 * 32767).toInt() + 1)
            assertTrue("peak $peak is audible", peak > 0.15 * 32767)
        }
    }

    @Test
    fun `envelope attacks over 15 ms and decays to the floor by 90 ms`() {
        val s = CueSynth.startCue()
        // before the lead and at the very start of the first note the gain is the 0.0001 floor
        assertTrue(s.take(at(0.005)).all { it.toInt() == 0 })
        fun peakIn(a: Double, b: Double) = (at(a) until at(b)).maxOf { abs(s[it].toInt()) }
        val p5 = peakIn(0.005, 0.0075) // attack just started
        val p20 = peakIn(0.018, 0.022) // end of the attack (0.005 + 0.015 = 0.020)
        val p60 = peakIn(0.055, 0.060) // mid decay
        val p94 = peakIn(0.090, 0.0949) // just before the note's end
        assertTrue("attack rises: $p5 < $p20", p5 < p20)
        assertTrue("decay falls: $p20 > $p60 > $p94", p20 > p60 && p60 > p94)
        assertTrue("the tail of the note is near silent: $p94", p94 < 0.01 * 32767)
        // exponential decay 0.2 -> 0.0001: at t = 35 ms into the note the gain is 0.2 * 0.0005^(20/75) = 0.0058
        assertTrue("mid decay peak $p60", p60 in 80..260)
    }

    @Test
    fun `start cue is C5 then E5 and stop cue is D5 then A4`() {
        val start = CueSynth.startCue()
        assertEquals(523.25, zcFreq(start, at(0.030), at(0.085)), 25.0)
        assertEquals(659.25, zcFreq(start, at(0.005 + 0.115 + 0.020), at(0.005 + 0.115 + 0.085)), 30.0)
        val stop = CueSynth.stopCue()
        assertEquals(587.33, zcFreq(stop, at(0.030), at(0.085)), 27.0)
        assertEquals(440.0, zcFreq(stop, at(0.005 + 0.115 + 0.020), at(0.005 + 0.115 + 0.085)), 25.0)
    }

    @Test
    fun `the gap between notes is quiet`() {
        val s = CueSynth.startCue()
        // note 1 ends at 0.005 + 0.09 = 0.095 (+10 ms tail at the floor gain), note 2 starts at 0.120
        val quiet = (at(0.097) until at(0.119)).maxOf { abs(s[it].toInt()) }
        assertTrue("gap peak $quiet", quiet < 0.01 * 32767)
    }

    @Test
    fun `wav header and payload`() {
        val samples = shortArrayOf(1, -2, 3)
        val b = CueSynth.wavBytes(samples, rate)
        assertEquals(44 + 6, b.size)
        assertEquals("RIFF", String(b, 0, 4))
        assertEquals("WAVEfmt ", String(b, 8, 8))
        assertEquals("data", String(b, 36, 4))
        val bb = java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        assertEquals(36 + 6, bb.getInt(4))
        assertEquals(1, bb.getShort(20).toInt()) // PCM
        assertEquals(1, bb.getShort(22).toInt()) // mono
        assertEquals(rate, bb.getInt(24))
        assertEquals(rate * 2, bb.getInt(28))
        assertEquals(16, bb.getShort(34).toInt())
        assertEquals(6, bb.getInt(40))
        assertEquals(-2, bb.getShort(46).toInt())
    }

    @Test
    fun `constants match sound rs`() {
        assertEquals(44_100, CueSynth.SAMPLE_RATE)
        assertEquals(0.09, CueSynth.NOTE_DURATION, 0.0)
        assertEquals(0.025, CueSynth.NOTE_GAP, 0.0)
        assertEquals(0.015, CueSynth.NOTE_ATTACK, 0.0)
        assertEquals(0.01, CueSynth.NOTE_TAIL, 0.0)
        assertEquals(0.005, CueSynth.LEAD, 0.0)
        assertEquals(0.2, CueSynth.MAX_GAIN, 0.0)
        assertEquals(0.0001, CueSynth.MIN_GAIN, 0.0)
        assertEquals(listOf(523.25f, 659.25f), CueSynth.START_NOTES.toList())
        assertEquals(listOf(587.33f, 440.0f), CueSynth.STOP_NOTES.toList())
    }
}
