package com.opentalk.android.bubble.anim

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EasingTest {
    @Test
    fun everyCurveHitsItsEndpoints() {
        for (b in listOf(Easing.HOUSE, Easing.CSS_EASE_OUT, Easing.TW_EASE_OUT, Easing.EASE_IN_OUT, Easing.PULSE, Easing.LINEAR)) {
            assertEquals(0f, b.ease(0f), 0f)
            assertEquals(1f, b.ease(1f), 0f)
            assertEquals(0f, b.ease(-1f), 0f)
            assertEquals(1f, b.ease(2f), 0f)
        }
    }

    @Test
    fun linearIsTheIdentity() {
        for (i in 0..10) assertEquals(i / 10f, Easing.LINEAR.ease(i / 10f), 1e-6f)
    }

    @Test
    fun everyCurveIsMonotonic() {
        for (b in listOf(Easing.HOUSE, Easing.CSS_EASE_OUT, Easing.TW_EASE_OUT, Easing.EASE_IN_OUT, Easing.PULSE)) {
            var prev = 0f
            for (i in 1..100) {
                val v = b.ease(i / 100f)
                assertTrue("curve decreased at $i: $v < $prev", v >= prev - 1e-5f)
                prev = v
            }
        }
    }

    @Test
    fun houseStartsSlowerThanItEndsFast() {
        // cubic-bezier(0.2, 0, 0, 1): at 10 % progress the value is small, at 50 % it is already most of the way
        assertTrue(Easing.HOUSE.ease(0.1f) < 0.2f)
        assertTrue(Easing.HOUSE.ease(0.5f) > 0.8f)
    }

    @Test
    fun knownMidpointsMatchTheCssCurves() {
        // reference values of the CSS curves at x = 0.5 (solved numerically)
        assertEquals(0.5f, Easing.EASE_IN_OUT.ease(0.5f), 1e-4f)
        assertEquals(0.5f, Easing.PULSE.ease(0.5f), 1e-4f)
        assertEquals(0.6846f, Easing.CSS_EASE_OUT.ease(0.5f), 2e-3f)
    }
}
