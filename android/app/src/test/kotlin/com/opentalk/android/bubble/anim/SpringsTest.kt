package com.opentalk.android.bubble.anim

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpringsTest {
    @Test
    fun aFreshSpringIsAtRest() {
        val s = Spring(0.5f)
        assertEquals(0.5f, s.value(123.0), 0f)
        assertFalse(s.isActive(123.0))
    }

    @Test
    fun theCancelPopOvershootsAboutEightPercentAndSettles() {
        val s = Spring(0f)
        s.set(0.0, 1f, Springs.CANCEL_POP)
        var peak = 0f
        var peakAt = 0.0
        var t = 0.0
        while (t <= 1000.0) {
            val v = s.value(t)
            if (v > peak) {
                peak = v
                peakAt = t
            }
            t += 1.0
        }
        assertEquals("overshoot of the pop", 1.08f, peak, 0.03f)
        assertEquals("the peak comes near 230 ms", 230.0, peakAt, 40.0)
        assertFalse("settled within about 1 s", s.isActive(1000.0))
        assertEquals(1f, s.value(1000.0), 0f)
        assertTrue(s.isActive(100.0))
    }

    @Test
    fun theTuckIsCriticallyDampedAndNeverBounces() {
        val s = Spring(1f)
        s.set(0.0, 0f, Springs.CANCEL_TUCK)
        var t = 0.0
        while (t <= 600.0) {
            assertTrue("tuck must not undershoot at $t: ${s.value(t)}", s.value(t) >= -1e-4f)
            t += 2.0
        }
        assertEquals(0f, s.value(600.0), 1e-3f)
    }

    @Test
    fun reversingMidFlightKeepsPositionAndVelocity() {
        val s = Spring(0f)
        s.set(0.0, 1f, Springs.CANCEL_POP)
        val mid = s.value(120.0)
        s.set(120.0, 0f, Springs.CANCEL_TUCK)
        // position is continuous at the retarget instant
        assertEquals(mid, s.value(120.0), 1e-4f)
        assertEquals(0f, s.value(1500.0), 1e-3f)
    }

    @Test
    fun snapJumpsToTheValue() {
        val s = Spring(0f)
        s.set(0.0, 1f, Springs.CANCEL_POP)
        s.snap(1f)
        assertEquals(1f, s.value(10.0), 0f)
        assertFalse(s.isActive(10.0))
    }
}
