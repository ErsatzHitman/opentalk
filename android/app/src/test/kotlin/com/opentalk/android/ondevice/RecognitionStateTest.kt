package com.opentalk.android.ondevice

import com.opentalk.android.model.SttErrorCode
import com.opentalk.android.model.SttException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RecognitionStateTest {
    private val ended = AtomicInteger()
    private val levels = ArrayList<Float>()
    private fun state() = RecognitionState(onEnded = { ended.incrementAndGet() }, onLevel = { levels += it })

    @Test
    fun `onEnded fires once, on the first of end of speech, results or error`() = runTest {
        val a = state()
        a.onEndOfSpeech()
        a.onResults(listOf("hello"))
        a.onError(7)
        assertEquals(1, ended.get())
        assertEquals("hello", a.awaitText(1_000))

        val b = state()
        b.onResults(listOf("x"))
        b.onEndOfSpeech()
        assertEquals(2, ended.get())

        val c = state()
        c.onError(3)
        c.onEndOfSpeech()
        assertEquals(3, ended.get())
    }

    @Test
    fun `text that arrived after onEnded is returned at once`() = runTest {
        val s = state()
        s.onEndOfSpeech()
        s.onResults(listOf("late but there"))
        assertEquals("late but there", s.awaitText(10))
    }

    @Test
    fun `an error is thrown as SttException by awaitText`() = runTest {
        val s = state()
        s.onError(OnDeviceMapping.ERROR_NETWORK)
        try {
            s.awaitText(1_000)
            fail()
        } catch (e: SttException) {
            assertEquals(SttErrorCode.UNREACHABLE, e.code)
        }
    }

    @Test
    fun `no match is NO_SPEECH`() = runTest {
        val s = state()
        s.onError(OnDeviceMapping.ERROR_NO_MATCH)
        try {
            s.awaitText(1_000)
            fail()
        } catch (e: SttException) {
            assertEquals(SttErrorCode.NO_SPEECH, e.code)
        }
    }

    @Test
    fun `waiting for a result that never comes times out as TIMEOUT`() = runTest {
        val s = state()
        try {
            s.awaitText(3_000) // virtual time
            fail()
        } catch (e: SttException) {
            assertEquals(SttErrorCode.TIMEOUT, e.code)
        }
    }

    @Test
    fun `the first outcome wins`() = runTest {
        val s = state()
        s.onResults(listOf("first"))
        s.onError(7)
        s.onResults(listOf("second"))
        assertEquals("first", s.awaitText(10))
    }

    @Test
    fun `empty results give an empty string, not an error`() = runTest {
        val s = state()
        s.onResults(emptyList())
        assertEquals("", s.awaitText(10))
    }

    @Test
    fun `rms levels are mapped and stop after the engine ended`() {
        val s = state()
        s.onRms(-2f)
        s.onRms(10f)
        assertEquals(listOf(0f, 1f), levels)
        s.onEndOfSpeech()
        s.onRms(10f)
        assertEquals(2, levels.size)
    }

    @Test
    fun `cancel stops callbacks and fails waiters with CANCELLED`() = runTest {
        val s = state()
        s.cancel()
        s.onEndOfSpeech()
        s.onResults(listOf("ignored"))
        assertEquals(0, ended.get())
        assertTrue(s.hasEnded)
        try {
            s.awaitText(10)
            fail()
        } catch (e: SttException) {
            assertEquals(SttErrorCode.CANCELLED, e.code)
        }
    }

    @Test
    fun `awaitReady returns true once listening, true after a failure, false on timeout`() = runTest {
        val a = state()
        assertFalse(a.awaitReady(500))
        a.onReadyForSpeech()
        assertTrue(a.awaitReady(500))
        val b = state()
        b.onError(8)
        assertTrue(b.awaitReady(500))
    }

    @Test
    fun `a segmented session is every segment in order and ends once`() = runTest {
        val a = state()
        a.onSegmentResults(listOf("first part"))
        assertFalse(a.hasOutcome)
        a.onSegmentResults(listOf("second part"))
        a.onEndOfSegmentedSession()
        assertEquals("first part second part", a.awaitText(1_000))
        assertEquals(1, ended.get())
    }

    @Test
    fun `no match after segments keeps the segments, without segments it is an error`() = runTest {
        val a = state()
        a.onSegmentResults(listOf("spoken"))
        a.onError(OnDeviceMapping.ERROR_NO_MATCH)
        assertEquals("spoken", a.awaitText(1_000))

        val b = state()
        b.onError(OnDeviceMapping.ERROR_NO_MATCH)
        try {
            b.awaitText(1_000)
            fail("expected NO_SPEECH")
        } catch (e: SttException) {
            assertEquals(SttErrorCode.NO_SPEECH, e.code)
        }

        val c = state()
        c.onSegmentResults(listOf("spoken"))
        c.onError(OnDeviceMapping.ERROR_NETWORK)
        try {
            c.awaitText(1_000)
            fail("expected UNREACHABLE")
        } catch (e: SttException) {
            assertEquals(SttErrorCode.UNREACHABLE, e.code)
        }
    }
}
