package com.opentalk.android.bubble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SnapMathTest {
    private val screenW = 1080f
    private val screenH = 2400f

    @Test
    fun nearestEdgePicksTheCloserSide() {
        assertEquals(SnapMath.Edge.LEFT, SnapMath.nearestEdge(100f, screenW))
        assertEquals(SnapMath.Edge.RIGHT, SnapMath.nearestEdge(900f, screenW))
        assertEquals("exactly the middle goes right", SnapMath.Edge.RIGHT, SnapMath.nearestEdge(540f, screenW))
    }

    @Test
    fun snappedXDocksWithTheMarginInsideTheScreen() {
        assertEquals(24f, SnapMath.snappedX(SnapMath.Edge.LEFT, screenW, 120f, 24f), 0f)
        assertEquals(1080f - 24f - 120f, SnapMath.snappedX(SnapMath.Edge.RIGHT, screenW, 120f, 24f), 0f)
    }

    @Test
    fun clampYKeepsTheBubbleBetweenTheInsets() {
        assertEquals(100f, SnapMath.clampY(-50f, 120f, 100f, 80f, screenH), 0f)
        assertEquals(2400f - 80f - 120f, SnapMath.clampY(9999f, 120f, 100f, 80f, screenH), 0f)
        assertEquals(500f, SnapMath.clampY(500f, 120f, 100f, 80f, screenH), 0f)
    }

    @Test
    fun clampYOnATinyScreenFallsBackToTheTopInset() {
        assertEquals(100f, SnapMath.clampY(50f, 500f, 100f, 100f, 400f), 0f)
    }

    @Test
    fun fractionRoundTripsThroughTheCentre() {
        val h = 120f
        for (f in listOf(0f, 0.25f, 0.6f, 1f)) {
            val top = SnapMath.fractionToY(f, h, 100f, 80f, screenH)
            val back = SnapMath.yToFraction(top + h / 2f, 100f, 80f, screenH)
            // the extremes clamp so the whole bubble stays visible; inside they round-trip exactly
            if (f in 0.1f..0.9f) assertEquals(f, back, 1e-5f) else assertTrue(back in 0f..1f)
        }
    }

    @Test
    fun fractionToYNeverLeavesTheScreen() {
        val top0 = SnapMath.fractionToY(0f, 120f, 100f, 80f, screenH)
        val top1 = SnapMath.fractionToY(1f, 120f, 100f, 80f, screenH)
        assertEquals(100f, top0, 0f)
        assertEquals(2400f - 80f - 120f, top1, 0f)
        assertEquals(SnapMath.fractionToY(0.5f, 120f, 100f, 80f, screenH), SnapMath.fractionToY(Float.NaN, 120f, 100f, 80f, screenH), 0f)
    }

    @Test
    fun yToFractionIsTheShareOfTheUsableHeight() {
        assertEquals(0.5f, SnapMath.yToFraction(100f + (2400f - 180f) / 2f, 100f, 80f, screenH), 1e-5f)
        assertEquals(0f, SnapMath.yToFraction(0f, 100f, 80f, screenH), 0f)
        assertEquals(1f, SnapMath.yToFraction(9999f, 100f, 80f, screenH), 0f)
        assertEquals(0.5f, SnapMath.yToFraction(10f, 100f, 100f, 200f), 0f)
    }

    @Test
    fun dismissHitIsInclusiveAtTheRadius() {
        assertTrue(SnapMath.dismissHit(10f, 10f, 10f, 10f, 5f))
        assertTrue(SnapMath.dismissHit(13f, 14f, 10f, 10f, 5f))
        assertFalse(SnapMath.dismissHit(14f, 14f, 10f, 10f, 5f))
    }

    @Test
    fun magnetDoesNothingOutsideItsRadius() {
        val p = SnapMath.magnet(500f, 500f, 100f, 100f, 72f)
        assertEquals(500f, p.x, 0f)
        assertEquals(500f, p.y, 0f)
    }

    @Test
    fun magnetPullsHarderTowardTheCentreAndLandsOnIt() {
        val near = SnapMath.magnet(110f, 100f, 100f, 100f, 72f)
        val far = SnapMath.magnet(160f, 100f, 100f, 100f, 72f)
        assertTrue("pulled closer than the input", near.x < 110f && far.x < 160f)
        assertTrue("the nearer point sticks harder (relative)", (110f - near.x) / 10f > (160f - far.x) / 60f)
        val on = SnapMath.magnet(100f, 100f, 100f, 100f, 72f)
        assertEquals(100f, on.x, 0f)
        // continuous at the rim
        val rim = SnapMath.magnet(171.99f, 100f, 100f, 100f, 72f)
        assertEquals(171.99f, rim.x, 0.05f)
    }

    @Test
    fun edgeWireValuesRoundTrip() {
        assertEquals(SnapMath.Edge.LEFT, SnapMath.Edge.fromWire("left"))
        assertEquals(SnapMath.Edge.RIGHT, SnapMath.Edge.fromWire("right"))
        assertEquals(SnapMath.Edge.RIGHT, SnapMath.Edge.fromWire("sideways"))
        assertEquals(SnapMath.Edge.RIGHT, SnapMath.Edge.fromWire(null))
    }
}
