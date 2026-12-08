package com.opentalk.android.bubble.anim

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WaveformModelTest {
    private fun heights(w: WaveformModel, t: Double): FloatArray = FloatArray(WaveformModel.BARS).also { w.heights(t, it) }

    @Test
    fun barHeightIsFourPlusLevelTimesEighteen() {
        assertEquals(4f, WaveformModel.barHeight(0f), 0f)
        assertEquals(13f, WaveformModel.barHeight(0.5f), 1e-5f)
        assertEquals(22f, WaveformModel.barHeight(1f), 1e-5f)
        assertEquals(4f, WaveformModel.barHeight(Float.NaN), 0f)
        assertEquals(22f, WaveformModel.barHeight(7f), 1e-5f)
    }

    @Test
    fun silenceShowsOnlyTheIdleRippleAboveTheFloor() {
        val w = WaveformModel()
        w.begin(0.0)
        var t = 0.0
        while (t <= 2000.0) {
            w.tick(t, 0f)
            t += 16.0
        }
        val h = heights(w, 2000.0)
        for (v in h) assertTrue("ripple stays between the floor and floor+2.6: $v", v >= 4f && v <= 4f + WaveformModel.IDLE_PX + 1e-4f)
        assertTrue("the ripple is visible", h.max() > 4.2f)
        // centre moves more than the ends (taper)
        assertTrue(WaveformModel.idlePx(5, 400.0) >= WaveformModel.idlePx(0, 400.0) * 0.9f)
    }

    @Test
    fun theRippleGrowsOutOfTheFloorAndFadesIn() {
        assertEquals(0f, WaveformModel.idlePx(5, 0.0), 0f)
        assertEquals(0f, WaveformModel.idlePx(5, -5.0), 0f)
        assertEquals(0f, WaveformModel.idlePx(5, Double.NaN), 0f)
    }

    @Test
    fun aSampleEntersOnTheRightAndEasesOverSeventyFiveMs() {
        val w = WaveformModel()
        w.begin(0.0)
        w.tick(0.0, 1f) // first sample at t = 0 enters on the right
        assertEquals("starts from silence", 4f, heights(w, 0.0)[10], 0.5f)
        w.tick(30.0, 1f) // too early for a second sample; only advances the easing
        val mid = heights(w, 30.0)[10]
        assertTrue("easing toward 22: $mid", mid > 4.5f && mid < 22f)
        w.tick(76.0, 1f)
        assertEquals(22f, heights(w, 76.0)[10], 0.05f)
        assertEquals("the others are untouched", 4f, heights(w, 76.0)[0], 0.5f)
    }

    @Test
    fun barsScrollOnePlaceLeftEveryEightyMs() {
        val w = WaveformModel()
        w.begin(0.0)
        w.tick(0.0, 1f)
        w.tick(80.0, 0f)
        w.tick(160.0, 0f) // the second sample has eased in by now
        // the first sample moved one bar left (index 9), the quiet one entered on the right
        val h = heights(w, 160.0)
        assertEquals(22f, h[9], 1.0f)
        assertEquals(4f, h[10], 1.5f)
    }

    @Test
    fun noSampleIsTakenBeforeTheStepElapses() {
        val w = WaveformModel()
        w.begin(0.0)
        w.tick(0.0, 0f)
        w.tick(40.0, 1f) // too early
        assertEquals(4f, heights(w, 200.0)[10], 0.6f)
    }

    @Test
    fun aSteadyLoudSignalSettlesAtOneHeightWithoutTheRipple() {
        val w = WaveformModel()
        w.begin(0.0)
        var t = 0.0
        while (t <= 1500.0) {
            w.tick(t, 0.5f)
            t += 16.0
        }
        for (v in heights(w, 1500.0)) assertEquals(13f, v, 0.01f)
    }

    @Test
    fun endFreezesThePicture() {
        val w = WaveformModel()
        w.begin(0.0)
        var t = 0.0
        while (t <= 1000.0) {
            w.tick(t, 0f)
            t += 16.0
        }
        w.end(1000.0)
        assertTrue(w.isLive(999.0))
        assertTrue(!w.isLive(1000.0))
        assertEquals(heights(w, 1000.0)[3], heights(w, 5000.0)[3], 1e-6f)
    }

    @Test
    fun tickIgnoresTimeGoingBackwardsAndNonFiniteInput() {
        val w = WaveformModel()
        w.begin(0.0)
        w.tick(100.0, 1f)
        w.tick(50.0, 0f)
        w.tick(Double.NaN, 1f)
        w.tick(176.0, 0f) // 76 ms after the sample: eased in, and no second sample yet
        assertEquals(22f, heights(w, 1000.0)[10], 0.1f)
    }
}
