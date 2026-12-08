package com.opentalk.android.bubble.anim

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EntranceTimelineTest {
    @Test
    fun theConstantsAreTheSpecifiedSequence() {
        assertEquals(260.0, EntranceTimeline.HOLD_MS, 0.0)
        assertEquals(300.0, EntranceTimeline.EXPAND_MS, 0.0)
        assertEquals(660.0, EntranceTimeline.WAVEFORM_AT_MS, 0.0)
        assertEquals(200.0, EntranceTimeline.WAVEFORM_FADE_MS, 0.0)
        assertEquals(300.0, EntranceTimeline.SHRINK_MS, 0.0)
        assertEquals(220.0, EntranceTimeline.CHROME_MS, 0.0)
        assertEquals(180.0, EntranceTimeline.ICON_SWAP_MS, 0.0)
        assertEquals(560.0, EntranceTimeline.EXPAND_END_MS, 0.0)
        assertEquals(860.0, EntranceTimeline.END_MS, 0.0)
    }

    @Test
    fun theCapsuleHoldsThenExpandsOnTheHouseCurve() {
        assertEquals(0f, EntranceTimeline.capsule(0.0), 0f)
        assertEquals(0f, EntranceTimeline.capsule(260.0), 0f)
        val mid = EntranceTimeline.capsule(260.0 + 150.0)
        assertTrue("past halfway at half time on HOUSE: $mid", mid > 0.5f && mid < 1f)
        assertEquals(1f, EntranceTimeline.capsule(560.0), 0f)
        assertEquals(1f, EntranceTimeline.capsule(5000.0), 0f)
    }

    @Test
    fun theWaveformAppearsAt660AndIsOpaqueAt860() {
        assertEquals(0f, EntranceTimeline.waveform(659.0), 0f)
        assertEquals(0f, EntranceTimeline.waveform(660.0), 0f)
        assertTrue(EntranceTimeline.waveform(760.0) in 0.3f..1f)
        assertEquals(1f, EntranceTimeline.waveform(860.0), 0f)
    }

    @Test
    fun theShrinkGoesFromOneToZeroOver300ms() {
        assertEquals(1f, EntranceTimeline.shrink(0.0), 0f)
        assertEquals(0f, EntranceTimeline.shrink(300.0), 0f)
        assertTrue(EntranceTimeline.shrink(100.0) < 1f)
    }
}
