package com.opentalk.android.bubble

import com.opentalk.android.model.UiPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BubbleAnimatorTest {
    private fun spec(id: Long = 1, hold: Long = 1600, error: Boolean = false) =
        ToastSpec(id, error, "Copied", retry = false, width = 90f, holdMs = hold)

    private fun scene(a: BubbleAnimator, t: Double) = BubbleScene().also { a.fill(it, t) }

    @Test
    fun idleHasNoTimersAndNoMotion() {
        val a = BubbleAnimator()
        assertFalse(a.isAnimating(0.0))
        assertFalse(a.isResizing(0.0))
        assertFalse(a.toastShowing(0.0))
        assertTrue(a.nextWakeAt().isNaN())
        val s = scene(a, 0.0)
        assertEquals(0f, s.compact, 0f)
        assertEquals(0f, s.cancelE, 0f)
        assertEquals(1f, s.logoAlpha, 0f)
        assertEquals(1f, s.edge, 0f)
    }

    @Test
    fun preparingDimsTheLogoPulsesAndFadesTheBorder() {
        val a = BubbleAnimator()
        a.setPhase(UiPhase.PREPARING, 0.0)
        assertTrue(a.isAnimating(1000.0))
        val s = scene(a, 1000.0)
        assertEquals("pulse at its trough", 0.5f * 0.7f, s.logoAlpha, 0.02f)
        assertEquals("border x0.6 once the chrome transition ran", 0.6f, scene(a, 400.0).edge, 1e-3f)
        assertEquals(0f, s.compact, 0f)
        assertTrue("cancel button pops out while preparing", scene(a, 400.0).cancelE > 0.5f)
    }

    @Test
    fun recordingEntranceFollows260_300_660_200() {
        val a = BubbleAnimator()
        a.setPhase(UiPhase.PREPARING, 0.0)
        a.setPhase(UiPhase.RECORDING, 1000.0)
        assertEquals("hold", 0f, scene(a, 1000.0 + 259.0).compact, 0f)
        assertTrue("expanding", scene(a, 1000.0 + 400.0).compact in 0.1f..0.999f)
        assertEquals("expanded", 1f, scene(a, 1000.0 + 560.0).compact, 1e-4f)
        assertEquals("waveform hidden before 660", 0f, scene(a, 1000.0 + 600.0).waveAlpha, 0f)
        assertTrue("waveform fading in", scene(a, 1000.0 + 760.0).waveAlpha in 0.1f..0.999f)
        assertEquals("waveform opaque at 860", 1f, scene(a, 1000.0 + 860.0).waveAlpha, 1e-4f)
        assertEquals("logo no longer pulses while recording", 1f, scene(a, 3000.0).logoAlpha, 1e-3f)
    }

    @Test
    fun thinkingShrinksTheCapsuleAndStartsTheGlow() {
        val a = BubbleAnimator()
        a.setPhase(UiPhase.RECORDING, 0.0)
        a.settle()
        a.setPhase(UiPhase.THINKING, 5000.0)
        assertEquals(1f, scene(a, 5000.0).compact, 1e-4f)
        assertTrue(scene(a, 5150.0).compact < 1f)
        assertEquals(0f, scene(a, 5300.0).compact, 1e-4f)
        val s = scene(a, 5110.0)
        assertTrue(s.glow in 0.1f..0.999f)
        assertEquals(110.0, s.glowElapsed, 1e-6)
        assertEquals(1f, scene(a, 5500.0).glow, 1e-4f)
        assertEquals(0.6f, scene(a, 5500.0).edge, 1e-3f)
        a.setPhase(UiPhase.IDLE, 8000.0)
        assertEquals(-1.0, scene(a, 8000.0).glowElapsed, 0.0)
        assertEquals(0f, scene(a, 8300.0).glow, 1e-4f)
    }

    @Test
    fun theWaveformRunsOnlyWhileRecordingAndFollowsTheLevel() {
        val a = BubbleAnimator()
        a.setPhase(UiPhase.RECORDING, 0.0)
        var t = 0.0
        while (t <= 1500.0) {
            a.tick(t, 1f)
            t += 16.0
        }
        val s = scene(a, 1500.0)
        for (h in s.heights) assertEquals(22f, h, 0.05f)
        a.setPhase(UiPhase.THINKING, 1500.0)
        // ticking during THINKING must not feed the waveform
        a.tick(1700.0, 0f)
        assertEquals(22f, scene(a, 1700.0).heights[10], 0.05f)
    }

    @Test
    fun theAppBubbleFadesInWithTheExpansionAndOutAtIdle() {
        val a = BubbleAnimator()
        a.setApp(present = true, iconChanged = false, now = 0.0)
        assertEquals("nothing while idle", 0f, scene(a, 10.0).bubbleT, 0f)
        a.setPhase(UiPhase.RECORDING, 100.0)
        assertEquals("waits for the hold", 0f, scene(a, 100.0 + 200.0).bubbleT, 0f)
        assertEquals(1f, scene(a, 100.0 + 260.0 + 300.0).bubbleT, 1e-4f)
        a.setPhase(UiPhase.IDLE, 2000.0)
        assertEquals(0f, scene(a, 2400.0).bubbleT, 1e-4f)
    }

    @Test
    fun noAppMeansNoBubbleEvenWhileBusy() {
        val a = BubbleAnimator()
        a.setPhase(UiPhase.RECORDING, 0.0)
        assertEquals(0f, scene(a, 2000.0).bubbleT, 0f)
        assertFalse(a.want().app)
    }

    @Test
    fun swappingTheIconCrossFadesOver180ms() {
        val a = BubbleAnimator()
        a.setApp(true, false, 0.0)
        a.setPhase(UiPhase.THINKING, 0.0)
        a.settle()
        a.setApp(true, true, 1000.0)
        assertEquals(0f, scene(a, 1000.0).iconMix, 1e-4f)
        assertTrue(scene(a, 1090.0).iconMix in 0.1f..0.99f)
        assertEquals(1f, scene(a, 1180.0).iconMix, 1e-4f)
    }

    @Test
    fun theFirstIconOfADictationDoesNotCrossFade() {
        val a = BubbleAnimator()
        a.setApp(true, true, 0.0) // not busy: the bubble is not visible
        assertEquals(1f, scene(a, 0.0).iconMix, 0f)
    }

    @Test
    fun aToastPopsOutHoldsAndTucksBack() {
        val a = BubbleAnimator()
        a.showToast(spec(hold = 1600), 0.0)
        assertTrue(a.toastShowing(0.0))
        assertEquals(1600.0, a.nextWakeAt(), 0.0)
        assertTrue(scene(a, 100.0).toastE > 0.2f)
        assertEquals(1f, scene(a, 1000.0).toastE, 0.01f)
        assertFalse("not yet", a.tick(1599.0, 0f))
        assertTrue("hold ran out", a.tick(1600.0, 0f))
        assertEquals(1L, a.expiredToastId)
        assertEquals("tucking", true, scene(a, 1700.0).toastE < 1f)
        a.tick(2500.0, 0f)
        assertNull("content is dropped once tucked", scene(a, 2500.0).toast)
        assertFalse(a.toastShowing(2500.0))
        assertTrue(a.nextWakeAt().isNaN())
    }

    @Test
    fun anErrorToastIsHeldWhileTouchedAndLingers1200msAfter() {
        val a = BubbleAnimator()
        a.showToast(spec(hold = 4000, error = true), 0.0)
        a.setToastHeld(true, 3000.0)
        assertFalse("held", a.tick(5000.0, 0f))
        assertTrue(a.nextWakeAt().isNaN())
        a.setToastHeld(false, 6000.0)
        assertEquals(7200.0, a.nextWakeAt(), 0.0)
        assertFalse(a.tick(7000.0, 0f))
        assertTrue(a.tick(7200.0, 0f))
    }

    @Test
    fun aNewToastReplacesTheContentAndRestartsTheHold() {
        val a = BubbleAnimator()
        a.showToast(spec(id = 1, hold = 1600), 0.0)
        a.showToast(spec(id = 2, hold = 4000), 1000.0)
        assertEquals(2L, a.currentToast?.id)
        assertEquals(5000.0, a.nextWakeAt(), 0.0)
    }

    @Test
    fun tuckingTwiceOrWithoutAToastIsHarmless() {
        val a = BubbleAnimator()
        a.tuckToast(0.0)
        a.showToast(spec(), 0.0)
        a.tuckToast(100.0)
        a.tuckToast(150.0)
        assertTrue(a.nextWakeAt().isNaN())
        assertNotNull(a.currentToast)
        a.tick(2000.0, 0f)
        assertNull(a.currentToast)
    }

    @Test
    fun aNewDictationTucksALingeringToast() {
        val a = BubbleAnimator()
        a.showToast(spec(hold = 4000), 0.0)
        a.setPhase(UiPhase.PREPARING, 500.0)
        assertTrue(a.nextWakeAt().isNaN())
        assertTrue(scene(a, 900.0).toastE < 1f)
    }

    @Test
    fun wantReflectsTheSettledExtents() {
        val a = BubbleAnimator()
        assertEquals(0f, a.want().compact, 0f)
        a.setApp(true, false, 0.0)
        a.setPhase(UiPhase.RECORDING, 0.0)
        val w = a.want()
        assertEquals(1f, w.compact, 0f)
        assertTrue(w.cancel)
        assertTrue(w.app)
        a.showToast(spec(), 0.0)
        assertEquals(90f, a.want().toastW, 0f)
    }

    @Test
    fun animatingIsFalseOnceIdleHasSettled() {
        val a = BubbleAnimator()
        a.setPhase(UiPhase.RECORDING, 0.0)
        a.setPhase(UiPhase.IDLE, 5000.0)
        assertTrue(a.isAnimating(5100.0))
        a.tick(8000.0, 0f)
        assertFalse(a.isAnimating(8000.0))
    }

    @Test
    fun resizingCoversExpansionAndTheCancelSpring() {
        val a = BubbleAnimator()
        a.setPhase(UiPhase.THINKING, 0.0)
        assertTrue(a.isResizing(50.0))
        assertFalse(a.isResizing(3000.0))
    }
}
