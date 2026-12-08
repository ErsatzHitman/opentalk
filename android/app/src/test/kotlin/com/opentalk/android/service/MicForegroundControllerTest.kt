package com.opentalk.android.service

import com.opentalk.android.model.MicEnsureResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MicForegroundControllerTest {
    private class FakePromoter(
        var permission: Boolean = true,
        var promoteResult: Boolean = false,
        var bootstrapStarts: Boolean = true,
    ) : MicPromoter {
        private val flow = MutableStateFlow(false)
        override val promoted: StateFlow<Boolean> = flow
        var promoteCalls = 0
        var bootstrapCalls = 0
        var demoteCalls = 0
        var hintCalls = 0

        /** Invoked when the bootstrap activity "runs": the test decides whether it promotes. */
        var onBootstrap: () -> Unit = {}

        override fun hasMicPermission() = permission
        override fun promoteMic(): Boolean {
            promoteCalls++
            if (promoteResult) flow.value = true
            return promoteResult
        }
        override fun demote() { demoteCalls++; flow.value = false }
        override fun startBootstrap(): Boolean { bootstrapCalls++; onBootstrap(); return bootstrapStarts }
        override fun notifyNeedsApp() { hintCalls++ }
        fun setPromoted(v: Boolean) { flow.value = v }
    }

    @Test
    fun withoutThePermissionNothingIsTried() = runTest {
        val p = FakePromoter(permission = false)
        val c = MicForegroundController(p, StandardTestDispatcher(testScheduler), useBootstrapActivity = true)
        assertEquals(MicEnsureResult.NO_PERMISSION, c.ensure())
        assertEquals(0, p.promoteCalls)
    }

    @Test
    fun alreadyPromotedIsReadyWithoutRetrying() = runTest {
        val p = FakePromoter()
        p.setPromoted(true)
        val c = MicForegroundController(p, StandardTestDispatcher(testScheduler), useBootstrapActivity = true)
        assertEquals(MicEnsureResult.READY, c.ensure())
        assertEquals(0, p.promoteCalls)
    }

    @Test
    fun r1DirectPromotionFromTheTapIsEnough() = runTest {
        val p = FakePromoter(promoteResult = true)
        val c = MicForegroundController(p, StandardTestDispatcher(testScheduler), useBootstrapActivity = true)
        assertEquals(MicEnsureResult.READY, c.ensure())
        assertEquals(1, p.promoteCalls)
        assertEquals(0, p.bootstrapCalls)
    }

    @Test
    fun r2TheBootstrapActivityPromotesWhenTheTapCouldNot() = runTest {
        val p = FakePromoter()
        p.onBootstrap = { p.setPromoted(true) }
        val c = MicForegroundController(p, StandardTestDispatcher(testScheduler), useBootstrapActivity = true)
        assertEquals(MicEnsureResult.READY, c.ensure())
        assertEquals(1, p.bootstrapCalls)
        assertEquals(0, p.hintCalls)
    }

    @Test
    fun r2WaitsUpToTheTimeoutThenFallsToR3() = runTest {
        val p = FakePromoter()
        val c = MicForegroundController(p, StandardTestDispatcher(testScheduler), useBootstrapActivity = true, bootstrapTimeoutMs = 1500)
        var result: MicEnsureResult? = null
        val job = launch { result = c.ensure() }
        testScheduler.advanceTimeBy(1400)
        testScheduler.runCurrent()
        assertEquals("still waiting for the bootstrap activity", null, result)
        testScheduler.advanceTimeBy(200)
        job.join()
        assertEquals(MicEnsureResult.NEEDS_APP_OPEN, result)
        assertEquals(1, p.hintCalls)
    }

    @Test
    fun theSwitchSkipsTheBootstrapActivity() = runTest {
        val p = FakePromoter()
        val c = MicForegroundController(p, StandardTestDispatcher(testScheduler), useBootstrapActivity = false)
        assertEquals(MicEnsureResult.NEEDS_APP_OPEN, c.ensure())
        assertEquals(0, p.bootstrapCalls)
        assertEquals(1, p.hintCalls)
    }

    @Test
    fun aRefusedBootstrapStartFallsStraightToR3() = runTest {
        val p = FakePromoter(bootstrapStarts = false)
        val c = MicForegroundController(p, StandardTestDispatcher(testScheduler), useBootstrapActivity = true)
        assertEquals(MicEnsureResult.NEEDS_APP_OPEN, c.ensure())
        assertEquals(1, p.bootstrapCalls)
    }

    @Test
    fun invalidateDemotesAndAfterASilencedPromotionR1IsNotTrustedAgain() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val p = FakePromoter(promoteResult = true)
        val c = MicForegroundController(p, dispatcher, useBootstrapActivity = true)
        assertEquals(MicEnsureResult.READY, c.ensure())
        assertEquals(1, p.promoteCalls)
        c.invalidate() // the recording was zero-filled although startForeground did not throw
        advanceUntilIdle()
        assertEquals(1, p.demoteCalls)
        assertFalse(p.promoted.value)
        // R1 would "succeed" again and be silenced again: go to the bootstrap activity, then the hint
        assertEquals(MicEnsureResult.NEEDS_APP_OPEN, c.ensure())
        assertEquals("R1 is skipped", 1, p.promoteCalls)
        assertEquals(1, p.bootstrapCalls)
        assertEquals(1, p.hintCalls)
    }

    @Test
    fun theBootstrapActivityRecoversAfterASilencedPromotionAndR1ComesBack() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val p = FakePromoter(promoteResult = true)
        val c = MicForegroundController(p, dispatcher, useBootstrapActivity = true)
        assertEquals(MicEnsureResult.READY, c.ensure())
        c.invalidate()
        advanceUntilIdle()
        p.onBootstrap = { p.setPromoted(true) }
        assertEquals(MicEnsureResult.READY, c.ensure())
        assertEquals(1, p.bootstrapCalls)
        assertEquals(1, p.promoteCalls)
        c.invalidate()
        advanceUntilIdle()
        p.onBootstrap = {}
        p.setPromoted(false)
        // an eligible context (the app became visible) promoted the service: trusted again afterwards
        p.setPromoted(true)
        assertEquals(MicEnsureResult.READY, c.ensure())
        p.setPromoted(false)
        assertEquals(MicEnsureResult.READY, c.ensure())
        assertEquals("R1 is used again", 2, p.promoteCalls)
    }

    @Test
    fun withoutTheBootstrapSwitchASilencedPromotionGoesStraightToTheHint() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val p = FakePromoter(promoteResult = true)
        val c = MicForegroundController(p, dispatcher, useBootstrapActivity = false)
        assertEquals(MicEnsureResult.READY, c.ensure())
        c.invalidate()
        advanceUntilIdle()
        assertEquals(MicEnsureResult.NEEDS_APP_OPEN, c.ensure())
        assertEquals(1, p.promoteCalls)
        assertEquals(1, p.hintCalls)
    }

    @Test
    fun theDefaultSwitchMirrorsTheServiceConstant() {
        assertTrue(BubbleService.USE_BOOTSTRAP_ACTIVITY)
    }
}
