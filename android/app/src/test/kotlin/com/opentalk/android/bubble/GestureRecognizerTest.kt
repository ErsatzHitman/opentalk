package com.opentalk.android.bubble

import org.junit.Assert.assertEquals
import org.junit.Test

class GestureRecognizerTest {
    private class Rec : GestureRecognizer.Listener {
        val log = mutableListOf<String>()
        override fun onTap() { log += "tap" }
        override fun onLongPress() { log += "long" }
        override fun onDragStart(x: Float, y: Float) { log += "start" }
        override fun onDragMove(x: Float, y: Float) { log += "move" }
        override fun onDragEnd(x: Float, y: Float, cancelled: Boolean) { log += if (cancelled) "end-cancelled" else "end" }
    }

    private fun recognizer(r: Rec) = GestureRecognizer(slopPx = 10f, longPressMs = 500, listener = r)

    @Test
    fun aQuickPressWithinTheSlopIsATap() {
        val r = Rec()
        val g = recognizer(r)
        g.down(100f, 100f, 0)
        g.move(104f, 103f, 50)
        g.up(104f, 103f, 120)
        assertEquals(listOf("tap"), r.log)
    }

    @Test
    fun movingBeyondTheSlopIsADragAndNeverATap() {
        val r = Rec()
        val g = recognizer(r)
        g.down(100f, 100f, 0)
        g.move(120f, 100f, 30)
        g.move(150f, 100f, 60)
        g.up(100f, 100f, 90) // back at the start: still no tap
        assertEquals(listOf("start", "move", "move", "end"), r.log)
    }

    @Test
    fun restingForTheLongPressTimeoutOpensTheMenuOnce() {
        val r = Rec()
        val g = recognizer(r)
        g.down(0f, 0f, 0)
        g.checkLongPress(499)
        g.checkLongPress(500)
        g.checkLongPress(900)
        g.up(0f, 0f, 1000)
        assertEquals(listOf("long"), r.log)
    }

    @Test
    fun theTimerFiringDirectlyAlsoOpensTheMenu() {
        val r = Rec()
        val g = recognizer(r)
        g.down(0f, 0f, 0)
        g.fireLongPress()
        g.up(0f, 0f, 700)
        assertEquals(listOf("long"), r.log)
    }

    @Test
    fun aLateUpWithoutTheTimerCountsAsALongPressNotATap() {
        val r = Rec()
        val g = recognizer(r)
        g.down(0f, 0f, 0)
        g.up(0f, 0f, 600)
        assertEquals(listOf("long"), r.log)
    }

    @Test
    fun movingBeforeTheTimeoutCancelsTheLongPress() {
        val r = Rec()
        val g = recognizer(r)
        g.down(0f, 0f, 0)
        g.move(30f, 0f, 200)
        g.checkLongPress(600)
        g.up(30f, 0f, 700)
        assertEquals(listOf("start", "move", "end"), r.log)
    }

    @Test
    fun aSystemCancelEndsADragButIsNeverATap() {
        val r = Rec()
        val g = recognizer(r)
        g.down(0f, 0f, 0)
        g.move(50f, 0f, 20)
        g.cancel(50f, 0f)
        assertEquals(listOf("start", "move", "end-cancelled"), r.log)
        assertEquals(GestureRecognizer.State.IDLE, g.state)

        val r2 = Rec()
        val g2 = recognizer(r2)
        g2.down(0f, 0f, 0)
        g2.cancel(0f, 0f)
        assertEquals(emptyList<String>(), r2.log)
    }

    @Test
    fun movesAfterTheMenuOpenedAreIgnored() {
        val r = Rec()
        val g = recognizer(r)
        g.down(0f, 0f, 0)
        g.checkLongPress(500)
        g.move(80f, 0f, 600)
        g.up(80f, 0f, 700)
        assertEquals(listOf("long"), r.log)
    }

    @Test
    fun theRecognizerIsReusableAfterEachGesture() {
        val r = Rec()
        val g = recognizer(r)
        g.down(0f, 0f, 0); g.up(0f, 0f, 10)
        g.down(0f, 0f, 20); g.move(40f, 0f, 30); g.up(40f, 0f, 40)
        g.down(0f, 0f, 50); g.up(0f, 0f, 60)
        assertEquals(listOf("tap", "start", "move", "end", "tap"), r.log)
    }
}
