package com.opentalk.android.bubble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Bounding boxes per state and side, derived here from the PLAN 7.2 constants rather than from the code under test. */
class BubbleLayoutTest {
    private val screenW = 400f
    private val screenH = 800f

    private fun params(side: SnapMath.Edge, unit: Float = 1f, ay: Float = 400f): BubbleLayout.Params {
        val p = BubbleLayout.Params()
        p.unit = unit
        p.side = side
        p.anchorX = if (side == SnapMath.Edge.RIGHT) screenW - 8f * unit - 20f * unit else 8f * unit + 20f * unit
        p.anchorY = ay
        p.screenW = screenW
        p.screenH = screenH
        p.insetTop = 24f
        return p
    }

    @Test
    fun idleBoxIsTheCirclePlusTheMargin() {
        val right = BubbleLayout.idleBox(params(SnapMath.Edge.RIGHT))
        // circle 40 centred at x = 372, y = 400, margin 10 on every side
        assertEquals(Box(372 - 20 - 10, 400 - 20 - 10, 372 + 20 + 10, 400 + 20 + 10), right)
        val left = BubbleLayout.idleBox(params(SnapMath.Edge.LEFT))
        assertEquals(Box(28 - 30, 370, 28 + 30, 430), left)
    }

    @Test
    fun recordingBoxHoldsCapsuleCancelAndAppBubbleOnTheInwardSide() {
        val p = params(SnapMath.Edge.RIGHT)
        val box = BubbleLayout.windowBox(p, BubbleLayout.Want(compact = 1f, cancel = true, app = true, toastW = 0f))
        // outer edge fixed at the circle's right edge (392) plus the margin; growth goes left
        assertEquals(392 + 10, box.right)
        // widest part: capsule 36 tall -> radius 18; cancel at overshoot 1.25, app bubble beyond it
        // inward edge of the capsule = 392 - 98 = 294; cancel slot = 1.25 * (8 + 36) = 55; app centre = 294 - (55 + 8 + 18)
        val appCentre = 294f - (1.25f * (8f + 36f) + 8f + 18f)
        assertEquals(Math.floor((appCentre - 18f - 10f).toDouble()).toInt(), box.left)
        // vertical: the cancel button at overshoot grows to radius 18 * (0.6 + 0.4 * 1.25) = 19.8 > the capsule's 18
        val half = 18f * (0.6f + 0.4f * 1.25f)
        assertEquals(Math.floor((400f - half - 10f).toDouble()).toInt(), box.top)
        assertEquals(Math.ceil((400f + half + 10f).toDouble()).toInt(), box.bottom)
    }

    @Test
    fun recordingBoxMirrorsOnTheLeftSide() {
        val r = BubbleLayout.windowBox(params(SnapMath.Edge.RIGHT), BubbleLayout.Want(1f, true, true, 0f))
        val l = BubbleLayout.windowBox(params(SnapMath.Edge.LEFT), BubbleLayout.Want(1f, true, true, 0f))
        assertEquals(r.width, l.width)
        assertEquals(r.height, l.height)
        assertEquals(8 + 0 - 10, l.left) // circle left edge 8 minus the margin
        assertTrue(l.right > l.left + 150)
    }

    @Test
    fun thinkingBoxIsACircleWithCancelAndAppBubble() {
        val p = params(SnapMath.Edge.RIGHT)
        val box = BubbleLayout.windowBox(p, BubbleLayout.Want(0f, true, true, 0f))
        // circle 40: inward edge at 352; cancel slot 1.25 * (8 + 40) = 60; app centre = 352 - (60 + 8 + 20)
        val appCentre = 352f - (1.25f * 48f + 8f + 20f)
        assertEquals(Math.floor((appCentre - 20f - 10f).toDouble()).toInt(), box.left)
        assertEquals(392 + 10, box.right)
    }

    @Test
    fun withoutAnAppBubbleTheBoxEndsAtTheCancelButton() {
        val withApp = BubbleLayout.windowBox(params(SnapMath.Edge.RIGHT), BubbleLayout.Want(1f, true, true, 0f))
        val without = BubbleLayout.windowBox(params(SnapMath.Edge.RIGHT), BubbleLayout.Want(1f, true, false, 0f))
        assertTrue(without.width < withApp.width)
        // cancel centre at overshoot: 294 - (-18 + 1.25 * 44) = 294 - 37 = 257, radius 19.8
        assertEquals(Math.floor((257f - 19.8f - 10f).toDouble()).toInt(), without.left)
    }

    @Test
    fun aToastAddsARoomAboveTheBubble() {
        val p = params(SnapMath.Edge.RIGHT)
        val idle = BubbleLayout.idleBox(p)
        val box = BubbleLayout.windowBox(p, BubbleLayout.Want(0f, false, false, toastW = 120f))
        assertTrue("toast room above", box.top < idle.top - 20)
        assertEquals("nothing is added below", idle.bottom, box.bottom)
        // the 28 high toast sits 8 above the circle (top 380): [344, 372] at rest, a bit more with the 1.25 overshoot
        assertTrue(box.top <= 380 - 8 - 28 - 10)
        // the toast stays inside the screen horizontally
        assertTrue(box.left >= 4 - 10)
        assertTrue("the spring overshoot may poke out a few px, the margin covers the shadow", box.right <= 400 + 10 + 10)
    }

    @Test
    fun theToastGoesBelowWhenThereIsNoRoomAbove() {
        val p = params(SnapMath.Edge.RIGHT, ay = 40f) // circle top at 20, inset top 24
        val g = BubbleLayout.Geometry()
        p.toastE = 1f
        p.toastW = 120f
        BubbleLayout.compute(p, g)
        assertTrue(g.toastBelow)
        assertTrue(g.toast.t > g.pill.b)
        val box = BubbleLayout.windowBox(p, BubbleLayout.Want(0f, false, false, 120f))
        assertTrue("room below instead of above", box.bottom > BubbleLayout.idleBox(p).bottom + 20)
    }

    @Test
    fun theToastIsClampedFourInsideTheScreen() {
        val p = params(SnapMath.Edge.RIGHT)
        val g = BubbleLayout.Geometry()
        p.toastE = 1f
        p.toastW = 200f
        BubbleLayout.compute(p, g)
        assertEquals(396f, g.toast.r, 0.01f) // 400 - 4
        assertEquals(200f, g.toast.w, 0.01f)
        val l = params(SnapMath.Edge.LEFT)
        l.toastE = 1f
        l.toastW = 200f
        BubbleLayout.compute(l, g)
        assertEquals(4f, g.toast.l, 0.01f)
    }

    @Test
    fun aToastWiderThanTheScreenIsShrunkToFit() {
        val p = params(SnapMath.Edge.RIGHT)
        val g = BubbleLayout.Geometry()
        p.toastE = 1f
        p.toastW = 900f
        BubbleLayout.compute(p, g)
        assertEquals(392f, g.toast.w, 0.01f)
    }

    @Test
    fun theCapsuleKeepsTheOuterEdgeWhileExpanding() {
        for (side in SnapMath.Edge.values()) {
            val p = params(side)
            val g = BubbleLayout.Geometry()
            val edgeOf = { r: FRect -> if (side == SnapMath.Edge.RIGHT) r.r else r.l }
            p.compact = 0f
            BubbleLayout.compute(p, g)
            val outer = edgeOf(g.pill)
            for (c in listOf(0.25f, 0.6f, 1f)) {
                p.compact = c
                BubbleLayout.compute(p, g)
                assertEquals(outer, edgeOf(g.pill), 1e-3f)
                assertEquals(400f, g.pill.cy, 1e-3f)
            }
            assertEquals(98f, g.pill.w, 1e-3f)
            assertEquals(36f, g.pill.h, 1e-3f)
        }
    }

    @Test
    fun theCancelButtonEmergesFromInsideThePillToItsSlot() {
        val p = params(SnapMath.Edge.RIGHT)
        p.compact = 1f
        val g = BubbleLayout.Geometry()
        p.cancelE = 0f
        BubbleLayout.compute(p, g)
        assertTrue("hidden inside the pill's inward end", g.cancelCx > g.pill.l && g.cancelCx < g.pill.r)
        assertEquals(18f * 0.6f, g.cancelR, 1e-3f)
        p.cancelE = 1f
        BubbleLayout.compute(p, g)
        assertEquals(g.pill.l - 8f - 18f, g.cancelCx, 1e-3f)
        assertEquals(18f, g.cancelR, 1e-3f)
    }

    @Test
    fun theUnitScalesEverythingProportionally() {
        val a = BubbleLayout.windowBox(params(SnapMath.Edge.RIGHT, unit = 1f), BubbleLayout.Want(1f, true, true, 100f))
        val b = BubbleLayout.windowBox(params(SnapMath.Edge.RIGHT, unit = 2f), BubbleLayout.Want(1f, true, true, 100f))
        assertEquals(a.width * 2.0, b.width.toDouble(), 3.0)
        assertEquals(a.height * 2.0, b.height.toDouble(), 3.0)
    }

    @Test
    fun boxContainsAndUnion() {
        val a = Box(0, 0, 10, 10)
        val b = Box(5, -5, 20, 8)
        assertEquals(Box(0, -5, 20, 10), a.union(b))
        assertTrue(a.union(b).contains(a))
        assertFalse(a.contains(b))
    }

    @Test
    fun anchorForDocksOnTheEdgeWithAnEightDpMargin() {
        val p = BubbleLayout.Params()
        BubbleLayout.anchorFor(SnapMath.Edge.RIGHT, 0.5f, unit = 3f, density = 3f, screenW = 1080f, screenH = 2400f, insetTop = 100f, insetBottom = 100f, out = p)
        // circle 120 px, margin 24 px: centre x = 1080 - 24 - 60
        assertEquals(996f, p.anchorX, 1e-3f)
        assertEquals(1200f, p.anchorY, 1e-3f)
        BubbleLayout.anchorFor(SnapMath.Edge.LEFT, 0.5f, 3f, 3f, 1080f, 2400f, 100f, 100f, p)
        assertEquals(84f, p.anchorX, 1e-3f)
    }
}
