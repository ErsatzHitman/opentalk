package com.opentalk.android.bubble.anim

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GlowMathTest {
    @Test
    fun pulseDipsToHalfAtTheMiddleOfTheTwoSecondCycle() {
        assertEquals(1f, GlowMath.pulseOpacity(0.0), 1e-5f)
        assertEquals(0.5f, GlowMath.pulseOpacity(1000.0), 1e-4f)
        assertEquals(1f, GlowMath.pulseOpacity(2000.0), 1e-5f)
        assertEquals(GlowMath.pulseOpacity(300.0), GlowMath.pulseOpacity(2300.0), 1e-5f)
    }

    @Test
    fun theOrbitTakes1600msAndRunsClockwiseFromTheTop() {
        assertEquals(0f, GlowMath.angleDeg(0.0), 0f)
        assertEquals(90f, GlowMath.angleDeg(400.0), 1e-3f)
        assertEquals(180f, GlowMath.angleDeg(800.0), 1e-3f)
        assertEquals(0f, GlowMath.angleDeg(1600.0), 1e-3f)
        // a sweep gradient starts at 3 o'clock: -90 puts its start at the top
        assertEquals(-90f, GlowMath.sweepRotationDeg(0.0), 0f)
        assertEquals(0f, GlowMath.sweepRotationDeg(400.0), 1e-3f)
    }

    @Test
    fun theHaloBreathesBetweenItsBounds() {
        var lo = 10f
        var hi = 0f
        var sLo = 10f
        var sHi = 0f
        var t = 0.0
        while (t < 1900.0) {
            lo = minOf(lo, GlowMath.breatheOpacity(t))
            hi = maxOf(hi, GlowMath.breatheOpacity(t))
            sLo = minOf(sLo, GlowMath.breatheScale(t))
            sHi = maxOf(sHi, GlowMath.breatheScale(t))
            t += 5.0
        }
        assertEquals(0.55f, lo, 0.01f)
        assertEquals(1f, hi, 0.01f)
        assertEquals(0.96f, sLo, 0.005f)
        assertEquals(1.05f, sHi, 0.005f)
    }

    @Test
    fun gradientStopsAreOrderedAndAlignedWithTheirColours() {
        for ((pos, colours) in listOf(
            GlowMath.RING_POSITIONS to GlowMath.RING_COLORS,
            GlowMath.COMET_POSITIONS to GlowMath.COMET_COLORS,
            GlowMath.HALO_POSITIONS to GlowMath.HALO_COLORS,
        )) {
            assertEquals(pos.size, colours.size)
            for (i in 1 until pos.size) assertTrue(pos[i] >= pos[i - 1])
            assertEquals(0f, pos.first(), 0f)
            assertEquals(1f, pos.last(), 0f)
        }
        // ring: core at 25 % alpha first, the near-white head last
        assertEquals(0x40, GlowMath.RING_COLORS.first() ushr 24)
        assertEquals(GlowMath.HEAD, GlowMath.RING_COLORS.last())
        // comet is transparent over the first 55 %
        assertEquals(0, GlowMath.COMET_COLORS[1] ushr 24)
    }

    @Test
    fun withAlphaScalesTheAlphaChannelOnly() {
        val half = GlowMath.withAlpha(0xFF112233.toInt(), 0.5f)
        assertEquals(0x112233, half and 0xFFFFFF)
        assertEquals(128, half ushr 24)
        assertEquals(0x00112233, GlowMath.withAlpha(0xFF112233.toInt(), 0f))
        assertEquals(0xFF112233.toInt(), GlowMath.withAlpha(0xFF112233.toInt(), 5f))
    }
}
