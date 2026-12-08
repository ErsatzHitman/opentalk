package com.opentalk.android.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ResamplerTest {
    private fun sine(rate: Int, hz: Double, secs: Double, amp: Double): FloatArray =
        FloatArray((rate * secs).toInt()) { (amp * sin(2.0 * PI * hz * it / rate)).toFloat() }

    private fun rms(v: FloatArray, from: Int = 0, to: Int = v.size): Double {
        var s = 0.0
        for (i in from until to) s += v[i].toDouble() * v[i]
        return sqrt(s / maxOf(to - from, 1))
    }

    private fun db(ratio: Double) = 20 * log10(ratio)

    private fun run(rateIn: Int, input: FloatArray): FloatArray {
        val r = Resampler.create(rateIn, 16_000)!!
        return r.process(input) + r.finish()
    }

    @Test
    fun `same rate or a zero rate needs no resampler`() {
        assertNull(Resampler.create(16_000, 16_000))
        assertNull(Resampler.create(0, 16_000))
        assertNull(Resampler.create(48_000, 0))
        assertNull(Resampler.create(-1, 16_000))
    }

    @Test
    fun `48k to 16k keeps a 1 kHz tone within 2 dB`() {
        val out = run(48_000, sine(48_000, 1_000.0, 1.0, 0.5))
        val got = rms(out, 2_000, out.size - 2_000)
        val expect = 0.5 / sqrt(2.0)
        assertTrue("rms $got vs $expect = ${db(got / expect)} dB", abs(db(got / expect)) < 2.0)
        // the Rust test is far tighter (1 %); keep that too
        assertTrue(abs(got - expect) / expect < 0.01)
    }

    @Test
    fun `48k to 16k removes what would alias, by at least 30 dB`() {
        // The desktop cutoff is 0.45 of the output RATE (7.2 kHz at 16 kHz), so 7 kHz is still inside the passband;
        // the first tone that folds back into the band (9 kHz -> 7 kHz) must already be 30 dB down.
        for (hz in listOf(9_000.0, 10_000.0, 12_000.0, 15_000.0)) {
            val out = run(48_000, sine(48_000, hz, 1.0, 0.5))
            val att = db(rms(out, 2_000, out.size - 2_000) / (0.5 / sqrt(2.0)))
            assertTrue("$hz Hz: only $att dB", att <= -30.0)
        }
    }

    @Test
    fun `the cutoff sits at 0_45 of the output rate like resample rs`() {
        val inband = run(48_000, sine(48_000, 6_000.0, 1.0, 0.5))
        val a6 = db(rms(inband, 2_000, inband.size - 2_000) / (0.5 / sqrt(2.0)))
        assertTrue("6 kHz is passed: $a6 dB", a6 > -1.0)
        val edge = run(48_000, sine(48_000, 7_200.0, 1.0, 0.5))
        val a72 = db(rms(edge, 2_000, edge.size - 2_000) / (0.5 / sqrt(2.0)))
        assertTrue("7.2 kHz is the transition band: $a72 dB", a72 < -2.0 && a72 > -12.0)
    }

    @Test
    fun `stopband tones are rejected like desktop`() {
        for ((rate, hz) in listOf(48_000 to 12_000.0, 44_100 to 12_000.0, 48_000 to 10_000.0)) {
            val out = run(rate, sine(rate, hz, 1.0, 0.5))
            val att = db(rms(out, 2_000, out.size - 2_000) / (0.5 / sqrt(2.0)))
            assertTrue("rate $rate tone $hz: only $att dB", att < -50.0)
        }
    }

    @Test
    fun `output length is floor(n times 16 over 48) and the tail is flushed`() {
        val n = 48_000
        val r = Resampler.create(48_000, 16_000)!!
        val body = r.process(FloatArray(n))
        assertTrue("without the flush the last samples are still held back", body.size < n / 3)
        val tail = r.finish()
        assertEquals(n * 16 / 48, body.size + tail.size)
        // a second finish adds nothing that is not silence-derived: the stream is simply continuing with zeros
        for (len in listOf(4_800, 9_600, 24_000, 96_000)) {
            val o = run(48_000, FloatArray(len))
            assertEquals("n=$len", len * 16 / 48, o.size)
        }
    }

    @Test
    fun `output length matches the ratio for other rates`() {
        for (rate in listOf(48_000, 44_100, 32_000, 22_050, 8_000, 96_000, 11_025)) {
            val out = run(rate, sine(rate, 440.0, 1.0, 0.5))
            assertTrue("rate $rate: ${out.size} samples", abs(out.size - 16_000) <= 80)
        }
    }

    @Test
    fun `tail flush keeps the last input samples audible`() {
        // a burst that ends exactly at the end of the input must still be in the output after finish()
        val input = FloatArray(4_800) { if (it >= 4_000) 0.5f else 0f }
        val out = run(48_000, input)
        assertTrue(out.takeLast(100).any { abs(it) > 0.3f })
    }

    @Test
    fun `tone frequency is preserved`() {
        val out = run(48_000, sine(48_000, 1_000.0, 1.0, 0.5))
        val mid = out.copyOfRange(2_000, out.size - 2_000)
        var crossings = 0
        for (i in 1 until mid.size) if (mid[i - 1] <= 0f && mid[i] > 0f) crossings++
        val hz = crossings / (mid.size / 16_000.0)
        assertTrue("estimated $hz Hz", abs(hz - 1_000.0) < 5.0)
    }

    @Test
    fun `chunking does not change the output`() {
        val input = sine(44_100, 733.0, 0.5, 0.4)
        val whole = run(44_100, input)
        val r = Resampler.create(44_100, 16_000)!!
        val parts = ArrayList<Float>()
        var i = 0
        var n = 1
        while (i < input.size) {
            val end = minOf(i + n, input.size)
            parts += r.process(input.copyOfRange(i, end)).toList()
            i = end
            n = n * 3 % 997 + 1
        }
        parts += r.finish().toList()
        assertArrayEquals(whole, parts.toFloatArray(), 0f)
    }

    @Test
    fun `upsampling works`() {
        val r = Resampler.create(8_000, 16_000)!!
        val out = r.process(sine(8_000, 500.0, 1.0, 0.5)) + r.finish()
        assertEquals(0.5 / sqrt(2.0), rms(out, 2_000, out.size - 2_000), 0.005)
    }

    @Test
    fun `pcm16 in and out`() {
        val r = Resampler.create(48_000, 16_000)!!
        val pcm = ShortArray(48_000) { (16_000 * sin(2 * PI * 1_000 * it / 48_000)).toInt().toShort() }
        val out = r.processShorts(pcm) + r.finishShorts()
        assertEquals(16_000, out.size)
        val peak = out.drop(2_000).take(12_000).maxOf { abs(it.toInt()) }
        assertTrue("peak $peak", peak in 15_000..17_000)
    }

    @Test
    fun `zeros stay exactly zero`() {
        val r = Resampler.create(44_100, 16_000)!!
        assertTrue((r.processShorts(ShortArray(44_100)) + r.finishShorts()).all { it.toInt() == 0 })
    }
}
