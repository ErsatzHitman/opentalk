package com.opentalk.android.audio

import com.opentalk.android.audio.LevelMeter.Hop
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Port of the unit tests of `audio/meter.rs` (same generators, same thresholds). */
class LevelMeterTest {
    /** Deterministic noise source (xorshift64, the same as the Rust tests). */
    private class Rng(var s: Long) {
        fun next(): Float {
            s = s xor (s shl 13)
            s = s xor (s ushr 7)
            s = s xor (s shl 17)
            return ((s ushr 11).toDouble() / (1L shl 53).toDouble()).toFloat() * 2f - 1f
        }
    }

    private fun dbToRms(db: Float) = 10f.pow(db / 20f)
    private fun toI16(x: Float): Short = (x * 32768f).roundToInt().coerceIn(-32768, 32767).toShort()

    private fun white(db: Float, ms: Int, rng: Rng): List<Short> {
        val a = dbToRms(db) * sqrt(3f)
        return List(ms * 16) { toI16(rng.next() * a) }
    }

    private fun ar1(db: Float, ms: Int, rng: Rng): List<Short> {
        val p = 0.9f
        var y = 0f
        val gain = dbToRms(db) * sqrt(1f - p * p) * sqrt(3f)
        return List(ms * 16) {
            y = p * y + rng.next()
            toI16(y * gain)
        }
    }

    private fun sine(hz: Float, rms: Float, ms: Int): List<Short> {
        val a = rms * sqrt(2f)
        return List(ms * 16) { n -> toI16(a * sin(2f * PI.toFloat() * hz * n / 16_000f)) }
    }

    private fun run(m: LevelMeter, pcm: List<Short>, packet: Int): List<Hop> {
        val out = ArrayList<Hop>()
        val arr = pcm.toShortArray()
        var i = 0
        while (i < arr.size) {
            val n = minOf(packet, arr.size - i)
            m.push(arr.copyOfRange(i, i + n), n) { out += it }
            i += n
        }
        return out
    }

    @Test
    fun `digital silence is exactly zero and the gate stays shut`() {
        val m = LevelMeter()
        val hops = run(m, List(16_000 * 5) { 0 }, 160)
        assertEquals(500, hops.size)
        assertTrue("digital silence must publish exactly 0.0", hops.all { it.level == 0f && !it.open })
        assertEquals(0L, m.stats().openHops)
        assertEquals(LevelMeter.FLOOR_MIN_DB, m.stats().floorDb, 0f)
    }

    @Test
    fun `bar level follows min(1, (rms x 8) to the power 0_75) with a dead zone`() {
        assertEquals(0f, LevelMeter.barLevel(0f), 0f)
        assertEquals(0f, LevelMeter.barLevel(0.0039f), 0f)
        assertEquals(0f, LevelMeter.barLevel(Float.NaN), 0f)
        assertEquals(0f, LevelMeter.barLevel(Float.POSITIVE_INFINITY), 0f)
        // just above the dead zone: (0.004 * 8)^0.75
        assertEquals((0.004f * 8f).pow(0.75f), LevelMeter.barLevel(0.004f), 1e-6f)
        assertEquals((0.05f * 8f).pow(0.75f), LevelMeter.barLevel(0.05f), 1e-6f)
        assertEquals(1f, LevelMeter.barLevel(0.2f), 0f) // (1.6)^0.75 > 1 is clamped
        assertEquals(1f, LevelMeter.barLevel(1f), 0f)
    }

    @Test
    fun `a minus 20 dBFS sine reads in the expected band`() {
        // RMS 0.1 -> (0.8)^0.75 = 0.846; the one-pole high-pass leaves a 200 Hz tone almost untouched.
        val hops = run(LevelMeter(), sine(200f, 0.1f, 1000), 160)
        val steady = hops.drop(20).map { it.level }
        val expected = LevelMeter.barLevel(0.1f)
        assertTrue("levels ${steady.min()}..${steady.max()} vs $expected", steady.all { abs(it - expected) < 0.06f })
        assertTrue(hops.takeLast(10).all { it.open })
    }

    @Test
    fun `stationary room noise never opens the gate`() {
        for (db in listOf(-60f, -50f, -45f, -40f)) {
            for (kind in 0..1) {
                val rng = Rng(0x9E3779B97F4A7C15uL.toLong() xor db.toLong())
                val pcm = if (kind == 0) white(db, 10_000, rng) else ar1(db, 10_000, rng)
                val hops = run(LevelMeter(), pcm, 160)
                val opened = hops.count { it.open }
                // below the dead zone (-48 dBFS) the bars stay flat; louder noise shows, as in OpenWhispr
                val nonzero = if (db <= -50f) hops.count { it.level != 0f } else 0
                assertEquals("$db dBFS ${if (kind == 0) "white" else "AR(1)"} noise: gate opened on $opened hops", 0, opened + nonzero)
            }
        }
    }

    @Test
    fun `dc offset is removed`() {
        val hops = run(LevelMeter(), List(16_000 * 3) { 300 }, 160)
        assertTrue("a constant offset is not sound", hops.all { it.level == 0f && !it.open && it.db < -100f })
        // offset plus quiet hiss: the hiss decides, not the offset
        val rng = Rng(7)
        val pcm = white(-58f, 5000, rng).map { (it + 300).coerceAtMost(32767).toShort() }
        val hops2 = run(LevelMeter(), pcm, 160)
        assertTrue("offset + hiss stays silent", hops2.all { it.level == 0f })
    }

    @Test
    fun `packet size does not change the result`() {
        val rng = Rng(11)
        val pcm = white(-60f, 1000, rng) + sine(200f, 0.05f, 600) + white(-60f, 800, rng)
        val a = run(LevelMeter(), pcm, 160)
        for (packet in listOf(1, 37, 160, 480, 1600, 7777)) {
            val b = run(LevelMeter(), pcm, packet)
            assertEquals("packet $packet", a.size, b.size)
            assertTrue("packet $packet: hop results must not depend on packetisation", a == b)
        }
    }

    private fun bursts(rms: Float): Pair<List<Short>, Int> {
        val rng = Rng(3)
        val pcm = ArrayList<Short>(white(-62f, 500, rng))
        repeat(6) {
            pcm += sine(200f, rms, 150)
            pcm += white(-62f, 100, rng)
        }
        return pcm to 500
    }

    @Test
    fun `bursts open the gate within two hops and follow the mapping`() {
        for (rms in listOf(0.01f, 0.03f, 0.1f, 0.2f)) {
            val (pcm, startMs) = bursts(rms)
            val hops = run(LevelMeter(), pcm, 160)
            val onsetHop = startMs / 10
            val opened = hops.indexOfFirst { it.open }
            assertTrue("rms $rms: gate opened at hop $opened, onset at $onsetHop (>20 ms late)", opened in 0..onsetHop + 1)
            val best = hops.drop(onsetHop).maxOf { it.level }
            assertTrue("rms $rms: best level $best should reach the mapped ${LevelMeter.barLevel(rms)}", best >= LevelMeter.barLevel(rms) * 0.9f)
            // the gate stays open through the 100 ms gaps (hold 150 ms), the level itself drops to 0 there
            val midGap = hops.subList(onsetHop + 15 + 5, onsetHop + 15 + 8)
            assertTrue("rms $rms: gap shows $midGap", midGap.all { it.open && it.level == 0f })
        }
    }

    @Test
    fun `the gate closes after the hold and the level is exactly zero again`() {
        val (burst, _) = bursts(0.05f)
        val pcm = burst + white(-62f, 600, Rng(5))
        val hops = run(LevelMeter(), pcm, 160)
        val lastLoud = hops.indexOfLast { it.db > -40f }
        val closed = lastLoud + hops.drop(lastLoud).indexOfFirst { !it.open }
        val holdHops = (LevelMeter.HOLD_MS / 10f).toInt()
        assertTrue("closed ${closed - lastLoud} hops after the last loud one", closed in lastLoud + holdHops..lastLoud + holdHops + 4)
        assertTrue(hops.drop(closed).all { it.level == 0f && !it.open })
    }

    @Test
    fun `quiet and hot microphones both use the range`() {
        val rng = Rng(21)
        val quiet = white(-65f, 600, rng) + sine(180f, dbToRms(-45f), 800)
        val hops = run(LevelMeter(), quiet, 160)
        val seg = hops.drop(60)
        assertTrue("a -45 dBFS speaker must open the gate", seg.any { it.open })
        assertTrue("a quiet speaker still draws a visible bar", seg.maxOf { it.level } >= 0.08f)

        val hot = white(-65f, 600, rng) + sine(180f, dbToRms(-12f), 1500) + sine(180f, dbToRms(-24f), 400)
        val hops2 = run(LevelMeter(), hot, 160)
        val loud = hops2.subList(60 + 100, 60 + 148).maxOf { it.level }
        val softer = hops2.last().level
        assertTrue("loud $loud", loud > 0.95f)
        assertTrue("softer $softer vs loud $loud", softer < loud - 0.2f && softer > 0f)
    }

    @Test
    fun `the floor follows a noise step and the gate closes again`() {
        val rng = Rng(99)
        val pcm = white(-60f, 2000, rng) + white(-45f, 12_000, rng)
        val stepHop = 200
        val m = LevelMeter()
        val hops = run(m, pcm, 160)
        assertTrue("the quiet room is silent", hops.take(stepHop).none { it.open })
        assertTrue("the step looks like sound first", hops.subList(stepHop, stepHop + 10).any { it.open })
        val closed = stepHop + hops.drop(stepHop).indexOfFirst { !it.open }
        assertTrue("floor catches up", closed >= stepHop)
        val secs = (closed - stepHop) / 100f
        assertTrue("took $secs s to accept the new noise as the floor", secs <= 10f)
        assertTrue("and the noise stays low in the lane", hops.drop(closed).all { it.level < 0.2f })
        assertTrue("floor ${m.stats().floorDb}", m.stats().floorDb > -52f && m.stats().floorDb < -43f)
        // the room goes quiet again: the floor snaps back down at once
        val quiet = run(m, white(-60f, 500, rng), 160)
        assertTrue("floor ${m.stats().floorDb}", m.stats().floorDb < -58f)
        assertTrue(quiet.none { it.open })
        // and speech over the quiet room opens the gate again
        assertTrue(run(m, sine(200f, 0.02f, 200), 160).any { it.open })
    }

    @Test
    fun `hysteresis prevents chatter near the threshold`() {
        val rng = Rng(1)
        val pcm = ArrayList<Short>(white(-65f, 600, rng))
        val centre = -48f + 0.5f
        for (k in 0 until 16 * 1500) {
            val wob = 2f * sin(2f * PI.toFloat() * k / (16f * 90f))
            val a = dbToRms(centre + wob) * sqrt(2f)
            pcm += toI16(a * sin(2f * PI.toFloat() * 300f * k / 16_000f))
        }
        val hops = run(LevelMeter(), pcm, 160)
        val flips = hops.zipWithNext().count { (a, b) -> a.open != b.open }
        assertTrue("$flips gate transitions around the threshold", flips <= 2)
        assertTrue(hops.any { it.open })
    }

    @Test
    fun `finite and bounded for extreme input`() {
        val m = LevelMeter()
        val loud = List(16_000) { n -> if (n % 2 == 0) Short.MAX_VALUE else Short.MIN_VALUE }
        val hops = run(m, loud, 160)
        assertTrue(hops.all { it.level.isFinite() && it.level in 0f..1f })
        assertTrue(hops.last().open && hops.last().level > 0.99f)
        val s = m.stats()
        assertTrue(s.floorDb <= LevelMeter.FLOOR_MAX_DB && s.floorDb >= LevelMeter.FLOOR_MIN_DB && s.openHops * 10 > s.hops * 9)
    }

    @Test
    fun `constants match meter rs`() {
        assertEquals(160, LevelMeter.HOP)
        assertEquals(320, LevelMeter.WINDOW)
        assertEquals(0.9725f, LevelMeter.HPF_R, 0f)
        assertEquals(-66f, LevelMeter.FLOOR_MIN_DB, 0f)
        assertEquals(-38f, LevelMeter.FLOOR_MAX_DB, 0f)
        assertEquals(9f, LevelMeter.OPEN_ABOVE_FLOOR_DB, 0f)
        assertEquals(5f, LevelMeter.CLOSE_ABOVE_FLOOR_DB, 0f)
        assertEquals(-48f, LevelMeter.OPEN_MIN_DB, 0f)
        assertEquals(-52f, LevelMeter.CLOSE_MIN_DB, 0f)
        assertEquals(150f, LevelMeter.HOLD_MS, 0f)
        assertEquals(0.004f, LevelMeter.DEAD_ZONE_RMS, 0f)
        assertEquals(8f, LevelMeter.LEVEL_GAIN, 0f)
        assertEquals(0.75f, LevelMeter.LEVEL_EXPONENT, 0f)
        assertEquals(-34f, LevelMeter.REF_MIN_DB, 0f)
        assertEquals(-10f, LevelMeter.REF_MAX_DB, 0f)
    }
}
