package com.opentalk.android.audio

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class StartGateTest {
    private class Rec(val name: String)

    @Test
    fun `a timely success is delivered and never discarded`() {
        val discarded = AtomicInteger()
        val rec = Rec("a")
        val got = StartGate(1_000, { rec }, { discarded.incrementAndGet() }).run()
        assertSame(rec, got)
        Thread.sleep(50)
        assertEquals(0, discarded.get())
    }

    @Test
    fun `timeout then late success discards the late value exactly once on the helper thread`() {
        val release = CountDownLatch(1)
        val discardedOn = ArrayList<String>()
        val discards = AtomicInteger()
        val discardDone = CountDownLatch(1)
        val rec = Rec("late")
        val gate = StartGate(
            80,
            { release.await(); rec },
            {
                synchronized(discardedOn) { discardedOn += Thread.currentThread().name }
                assertSame(rec, it)
                discards.incrementAndGet()
                discardDone.countDown()
            },
        )
        val t0 = System.nanoTime()
        try {
            gate.run()
            fail("expected a timeout")
        } catch (e: StartTimeoutException) {
            assertEquals(80, e.timeoutMs)
        }
        assertTrue("returned at the deadline, not later", (System.nanoTime() - t0) / 1_000_000 < 1_000)
        assertEquals("nothing discarded before the helper finishes", 0, discards.get())
        release.countDown()
        assertTrue(discardDone.await(2, TimeUnit.SECONDS))
        Thread.sleep(50)
        assertEquals(1, discards.get())
        assertEquals(listOf("rec-open"), synchronized(discardedOn) { discardedOn.toList() })
    }

    @Test
    fun `timeout then late failure is ignored`() {
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val discards = AtomicInteger()
        val gate = StartGate<Rec>(
            50,
            { release.await(); finished.countDown(); throw IllegalStateException("late boom") },
            { discards.incrementAndGet() },
        )
        try {
            gate.run()
            fail("expected a timeout")
        } catch (_: StartTimeoutException) {
        }
        release.countDown()
        assertTrue(finished.await(2, TimeUnit.SECONDS))
        Thread.sleep(50)
        assertEquals(0, discards.get())
    }

    @Test
    fun `a starter exception is propagated unchanged`() {
        val boom = IllegalArgumentException("no mic")
        val gate = StartGate<Rec>(1_000, { throw boom }, { fail("nothing to discard") })
        try {
            gate.run()
            fail("expected the exception")
        } catch (e: IllegalArgumentException) {
            assertSame(boom, e)
        }
    }

    @Test
    fun `a security exception keeps its type`() {
        val gate = StartGate<Rec>(1_000, { throw SecurityException("denied") }, { })
        try {
            gate.run()
            fail()
        } catch (e: SecurityException) {
            assertEquals("denied", e.message)
        }
    }

    @Test
    fun `a result that lands just at the deadline still counts`() {
        val rec = Rec("edge")
        val got = StartGate(400, { Thread.sleep(150); rec }, { fail("must not be discarded") }).run()
        assertSame(rec, got)
    }

    @Test
    fun `abandon releases the waiter at once and discards the late recorder once`() {
        val release = CountDownLatch(1)
        val discards = AtomicInteger()
        val discarded = CountDownLatch(1)
        val gate = StartGate(10_000, { release.await(); Rec("x") }, {
            discards.incrementAndGet()
            discarded.countDown()
        })
        val abandoner = Thread { Thread.sleep(60); gate.abandon() }
        abandoner.start()
        val t0 = System.nanoTime()
        try {
            gate.run()
            fail("expected abandonment")
        } catch (_: StartAbandonedException) {
        }
        assertTrue("released long before the 10 s deadline", (System.nanoTime() - t0) / 1_000_000 < 2_000)
        release.countDown()
        assertTrue(discarded.await(2, TimeUnit.SECONDS))
        Thread.sleep(50)
        assertEquals(1, discards.get())
    }

    @Test
    fun `interrupting the waiter abandons the slot and discards the late value`() {
        val release = CountDownLatch(1)
        val discarded = CountDownLatch(1)
        val gate = StartGate(10_000, { release.await(); Rec("x") }, { discarded.countDown() })
        var thrown: Throwable? = null
        val waiter = Thread {
            try {
                gate.run()
            } catch (t: Throwable) {
                thrown = t
            }
        }
        waiter.start()
        Thread.sleep(60)
        waiter.interrupt()
        waiter.join(2_000)
        assertTrue(thrown is InterruptedException)
        release.countDown()
        assertTrue(discarded.await(2, TimeUnit.SECONDS))
    }

    @Test
    fun `a discard that throws does not escape`() {
        val release = CountDownLatch(1)
        val attempted = CountDownLatch(1)
        val gate = StartGate(40, { release.await(); Rec("x") }, { attempted.countDown(); throw IllegalStateException("cannot stop") })
        try {
            gate.run()
            fail()
        } catch (_: StartTimeoutException) {
        }
        release.countDown()
        assertTrue(attempted.await(2, TimeUnit.SECONDS))
    }

    @Test
    fun `run may only be called once`() {
        val gate = StartGate(1_000, { Rec("a") }, { })
        gate.run()
        try {
            gate.run()
            fail()
        } catch (_: IllegalStateException) {
        }
    }
}
