package com.opentalk.android.bubble.anim

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackTest {
    @Test
    fun holdsItsInitialValueUntilScheduled() {
        val t = Track(0f)
        assertEquals(0f, t.value(100.0), 0f)
        assertFalse(t.isActive(100.0))
    }

    @Test
    fun transitionRunsOverItsDuration() {
        val t = Track(0f)
        t.setAt(100.0, 1f, 300.0, Easing.LINEAR)
        assertEquals(0f, t.value(100.0), 1e-6f)
        assertEquals(0.5f, t.value(250.0), 1e-5f)
        assertEquals(1f, t.value(400.0), 1e-6f)
        assertTrue(t.isActive(399.0))
        assertFalse(t.isActive(400.0))
        assertEquals(1f, t.target, 0f)
    }

    @Test
    fun aFutureSegmentWaitsForItsStart() {
        // the entrance: shrink now, expand after the hold
        val t = Track(0f)
        t.setAt(0.0, 0f, 300.0, Easing.HOUSE)
        t.setAt(260.0, 1f, 300.0, Easing.HOUSE)
        assertEquals(0f, t.value(259.0), 0f)
        assertTrue(t.value(400.0) > 0f)
        assertEquals(1f, t.value(560.0), 1e-6f)
    }

    @Test
    fun retargetingStartsFromTheCurrentValue() {
        val t = Track(0f)
        t.setAt(0.0, 1f, 100.0, Easing.LINEAR)
        t.setAt(50.0, 0f, 100.0, Easing.LINEAR)
        assertEquals(0.5f, t.value(50.0), 1e-5f)
        assertEquals(0f, t.value(150.0), 1e-5f)
    }

    @Test
    fun snapClearsTheSegments() {
        val t = Track(0f)
        t.setAt(0.0, 1f, 100.0, Easing.LINEAR)
        t.snap(0.25f)
        assertEquals(0.25f, t.value(50.0), 0f)
        assertEquals(0.25f, t.target, 0f)
    }
}
