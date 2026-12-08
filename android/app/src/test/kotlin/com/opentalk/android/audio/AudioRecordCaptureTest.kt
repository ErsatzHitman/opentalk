package com.opentalk.android.audio

import com.opentalk.android.api.CaptureException
import com.opentalk.android.api.CaptureFailure
import com.opentalk.android.model.CapturedAudio
import com.opentalk.android.testing.RecordingCaptureSink
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** [AudioRecordCapture] driven by a [FakeAudioSource]: every non-hardware decision of the capture layer. */
class AudioRecordCaptureTest {
    private val sink = RecordingCaptureSink()
    private val toClose = ArrayList<AudioRecordCapture>()

    @After
    fun tearDown() {
        toClose.forEach { it.cancel() }
    }

    private fun capture(factory: AudioSourceFactory, rates: IntArray = AudioRecordCapture.FALLBACK_RATES) =
        AudioRecordCapture(factory, rates, prioritize = {}).also { toClose += it }

    private fun single(source: FakeAudioSource) = capture(FakeSourceFactory(mapOf(16_000 to source)))

    private fun ramp(from: Int, n: Int = 320) = ShortArray(n) { (from + it + 1).toShort() }

    private fun tone(n: Int, hz: Double = 220.0, rate: Int = 16_000, amp: Double = 8_000.0, from: Int = 0) =
        ShortArray(n) { (amp * sin(2 * PI * hz * (from + it) / rate)).toInt().toShort() }

    private fun stop(c: AudioRecordCapture): CapturedAudio = runBlocking { c.stop() }

    @Test
    fun `leading audio is discarded and the rest is kept in order`() {
        // 1 s of a counting signal in 50 chunks; the first 200 ms (3200 samples) are dropped
        val src = FakeAudioSource(generator = { i -> if (i < 50) ShortArray(320) { k -> (i * 320 + k + 1).toShort() } else null })
        val c = single(src)
        runBlocking { c.start(null, 200, sink) }
        assertTrue(c.isActive)
        assertTrue(src.drained.await(5, TimeUnit.SECONDS))
        val out = stop(c)
        assertFalse(out.deviceLost)
        assertEquals(16_000 - 3_200, out.pcm.samples.size)
        assertEquals(3_201, out.pcm.samples.first().toInt())
        assertEquals(16_000, out.pcm.samples.last().toInt())
        assertEquals("onPcm reports exactly what was kept", out.pcm.samples.size, sink.pcmCount)
        assertEquals(0, sink.silencedCount)
        assertFalse(c.isActive)
    }

    @Test
    fun `a discard that ends mid chunk keeps the rest of that chunk`() {
        val src = FakeAudioSource(generator = { i -> if (i < 3) ramp((i * 320).toInt()) else null })
        val c = single(src)
        runBlocking { c.start(null, 25, sink) } // 400 samples: 1 chunk + 80 of the second
        assertTrue(src.drained.await(5, TimeUnit.SECONDS))
        val out = stop(c)
        assertEquals(960 - 400, out.pcm.samples.size)
        assertEquals(401, out.pcm.samples.first().toInt())
    }

    @Test
    fun `the buffer is capped at 5 minutes`() {
        // 5 min + 3 s of non-zero audio, delivered as fast as the reader can take it
        val chunk = ShortArray(320) { 100 }
        val chunks = (5 * 60 + 3) * 50L
        val src = FakeAudioSource(generator = { i -> if (i < chunks) chunk else null })
        val c = single(src)
        runBlocking { c.start(null, 0, sink) }
        assertTrue(src.drained.await(30, TimeUnit.SECONDS))
        val out = stop(c)
        assertEquals(300 * 16_000, out.pcm.samples.size)
        assertEquals(300_000L, out.pcm.durationMs)
        assertEquals("onPcm stops with the buffer", 300 * 16_000, sink.pcmCount)
    }

    @Test
    fun `cancel releases the recorder once and discards the audio`() {
        val src = FakeAudioSource(generator = { ramp(0) })
        val c = single(src)
        runBlocking { c.start(null, 0, sink) }
        waitFor(what = "audio") { sink.pcmCount > 0 }
        c.cancel()
        assertTrue("released", src.released.await(5, TimeUnit.SECONDS))
        assertEquals(1, src.releaseCalls.get())
        assertFalse(c.isActive)
        val out = stop(c)
        assertTrue(out.pcm.isEmpty)
        c.cancel() // idempotent
        assertEquals(1, src.releaseCalls.get())
    }

    @Test
    fun `stop is idempotent and releases once`() {
        val src = FakeAudioSource(generator = { i -> if (i < 10) ramp((i * 320).toInt()) else null })
        val c = single(src)
        runBlocking { c.start(null, 0, sink) }
        assertTrue(src.drained.await(5, TimeUnit.SECONDS))
        val a = stop(c)
        val b = stop(c)
        assertEquals(3_200, a.pcm.samples.size)
        assertArrayEquals(a.pcm.samples, b.pcm.samples)
        assertEquals(1, src.releaseCalls.get())
        // a stop with nothing ever started is empty, not an error
        assertTrue(stop(capture(FakeSourceFactory(emptyMap()))).pcm.isEmpty)
    }

    @Test
    fun `a dead object error keeps what was captured and flags deviceLost`() {
        val src = FakeAudioSource()
        repeat(5) { src.feed(ramp(it * 320)) }
        src.feedError(AudioSource.ERROR_DEAD_OBJECT)
        val c = single(src)
        runBlocking { c.start(null, 0, sink) }
        waitFor(what = "the reader to stop") { !c.isActive }
        val out = stop(c)
        assertTrue(out.deviceLost)
        assertEquals(5 * 320, out.pcm.samples.size)
        assertEquals(1, src.releaseCalls.get())
    }

    @Test
    fun `a normal stop is not deviceLost`() {
        val src = FakeAudioSource(generator = { i -> if (i < 5) ramp((i * 320).toInt()) else null })
        val c = single(src)
        runBlocking { c.start(null, 0, sink) }
        assertTrue(src.drained.await(5, TimeUnit.SECONDS))
        assertFalse(stop(c).deviceLost)
    }

    @Test
    fun `a start that blocks past the timeout throws TIMEOUT and the late recorder is released exactly once`() {
        val gate = CountDownLatch(1)
        val src = FakeAudioSource().also { it.startGate = gate; it.feed(ramp(0)) }
        val c = single(src)
        val t0 = System.nanoTime()
        try {
            runBlocking { c.start(null, 0, sink, timeoutMs = 150) }
            fail("expected TIMEOUT")
        } catch (e: CaptureException) {
            assertEquals(CaptureFailure.TIMEOUT, e.failure)
        }
        assertTrue("returned at the deadline", (System.nanoTime() - t0) / 1_000_000 < 2_000)
        assertFalse(c.isActive)
        assertEquals("the recorder is still stuck in start()", 0, src.releaseCalls.get())
        gate.countDown() // the HAL finally answers
        assertTrue("late recorder released", src.released.await(5, TimeUnit.SECONDS))
        Thread.sleep(100)
        assertEquals(1, src.releaseCalls.get())
        assertEquals(1, src.stopCalls.get())
        assertEquals("nothing was ever delivered to the sink", 0, sink.pcmCount)
        assertTrue(stop(c).pcm.isEmpty)
    }

    @Test
    fun `a start that fails late after the timeout releases the recorder once too`() {
        val gate = CountDownLatch(1)
        val src = FakeAudioSource().also { it.startGate = gate; it.startFailure = IllegalStateException("boom") }
        val c = single(src)
        try {
            runBlocking { c.start(null, 0, sink, timeoutMs = 100) }
            fail()
        } catch (e: CaptureException) {
            assertEquals(CaptureFailure.TIMEOUT, e.failure)
        }
        gate.countDown()
        assertTrue(src.released.await(5, TimeUnit.SECONDS))
        Thread.sleep(50)
        assertEquals(1, src.releaseCalls.get())
    }

    @Test
    fun `a start failure is START_FAILED and the recorder is released`() {
        val src = FakeAudioSource().also { it.startFailure = IllegalStateException("recorder did not start") }
        val c = single(src)
        try {
            runBlocking { c.start(null, 0, sink) }
            fail()
        } catch (e: CaptureException) {
            assertEquals(CaptureFailure.START_FAILED, e.failure)
        }
        assertEquals(1, src.releaseCalls.get())
        assertFalse(c.isActive)
    }

    @Test
    fun `a missing RECORD_AUDIO grant is NO_PERMISSION`() {
        val c = capture(FakeSourceFactory(emptyMap(), failure = SecurityException("no")))
        try {
            runBlocking { c.start(null, 0, sink) }
            fail()
        } catch (e: CaptureException) {
            assertEquals(CaptureFailure.NO_PERMISSION, e.failure)
        }
    }

    @Test
    fun `no usable recorder at any rate is START_FAILED and every rate was tried in order`() {
        val f = FakeSourceFactory(emptyMap())
        try {
            runBlocking { capture(f).start(7, 0, sink) }
            fail()
        } catch (e: CaptureException) {
            assertEquals(CaptureFailure.START_FAILED, e.failure)
        }
        assertEquals(listOf(16_000, 48_000, 44_100, 32_000), f.opened.map { it.first })
        assertTrue("the device id is passed on", f.opened.all { it.second == 7 })
    }

    @Test
    fun `a recorder that delivers nothing is START_FAILED`() {
        val src = FakeAudioSource()
        src.feedError(AudioSource.ERROR_INVALID_OPERATION)
        try {
            runBlocking { single(src).start(null, 0, sink) }
            fail()
        } catch (e: CaptureException) {
            assertEquals(CaptureFailure.START_FAILED, e.failure)
        }
        assertEquals(1, src.releaseCalls.get())
    }

    @Test
    fun `zero filled input calls onSilenced exactly once`() {
        val src = FakeAudioSource(generator = { i -> if (i < 100) ShortArray(320) else null }) // 2 s of zeros
        val c = single(src)
        runBlocking { c.start(null, 0, sink) }
        assertTrue(src.drained.await(5, TimeUnit.SECONDS))
        assertEquals(1, sink.silencedCount)
        stop(c)
        assertEquals(1, sink.silencedCount)
    }

    @Test
    fun `the probe window starts after the leading discard`() {
        // 260 ms of cue bleed (non-zero) is discarded, then zeros: silenced. Without the discard the bleed would
        // have proven the stream live.
        val src = FakeAudioSource(generator = { i ->
            when {
                i < 13 -> ShortArray(320) { 500 }
                i < 60 -> ShortArray(320)
                else -> null
            }
        })
        val c = single(src)
        runBlocking { c.start(null, 260, sink) }
        assertTrue(src.drained.await(5, TimeUnit.SECONDS))
        assertEquals(1, sink.silencedCount)
    }

    @Test
    fun `single LSB noise is not silenced`() {
        val src = FakeAudioSource(generator = { i -> if (i < 100) ShortArray(320).also { if (i == 10L) it[5] = 1 } else null })
        val c = single(src)
        runBlocking { c.start(null, 0, sink) }
        assertTrue(src.drained.await(5, TimeUnit.SECONDS))
        assertEquals(0, sink.silencedCount)
    }

    @Test
    fun `speech is not silenced`() {
        val src = FakeAudioSource(generator = { i -> if (i < 100) tone(320, from = (i * 320).toInt()) else null })
        val c = single(src)
        runBlocking { c.start(null, 0, sink) }
        assertTrue(src.drained.await(5, TimeUnit.SECONDS))
        assertEquals(0, sink.silencedCount)
        assertTrue("the meter saw the tone", sink.levels.any { it > 0.3f })
    }

    @Test
    fun `isClientSilenced triggers onSilenced even for non zero audio`() {
        val src = FakeAudioSource(generator = { i -> if (i < 100) ShortArray(320) else null }).also { it.clientSilenced = true }
        val c = single(src)
        runBlocking { c.start(null, 0, sink) }
        waitFor(what = "onSilenced") { sink.silencedCount > 0 }
        assertTrue(src.drained.await(5, TimeUnit.SECONDS))
        assertEquals(1, sink.silencedCount)
    }

    @Test
    fun `injected audio is exempt from the silence probe`() {
        val src = FakeAudioSource(silenceProbeApplies = false, generator = { i -> if (i < 100) ShortArray(320) else null })
        val c = single(src)
        runBlocking { c.start(null, 0, sink) }
        assertTrue(src.drained.await(5, TimeUnit.SECONDS))
        assertEquals(0, sink.silencedCount)
    }

    @Test
    fun `a refused 16 kHz falls back to 48 kHz and still yields 16 kHz samples`() {
        // 1 s of a 1 kHz tone at 48 kHz in 20 ms (960 sample) chunks
        val src48 = FakeAudioSource(sampleRate = 48_000, generator = { i -> if (i < 50) tone(960, hz = 1_000.0, rate = 48_000, from = (i * 960).toInt()) else null })
        val factory = FakeSourceFactory(mapOf(16_000 to null, 48_000 to src48))
        val c = capture(factory)
        runBlocking { c.start(null, 0, sink) }
        assertEquals(listOf(16_000, 48_000), factory.opened.map { it.first })
        assertTrue(src48.drained.await(5, TimeUnit.SECONDS))
        val out = stop(c)
        // the tail is flushed on stop: one second at 48 kHz is exactly 16000 samples at 16 kHz
        assertEquals(16_000, out.pcm.samples.size)
        val mid = out.pcm.samples.slice(2_000 until 14_000)
        val rms = Math.sqrt(mid.sumOf { it.toDouble() * it } / mid.size)
        assertEquals(8_000 / Math.sqrt(2.0), rms, 8_000 / Math.sqrt(2.0) * 0.02)
        assertTrue("the meter sees 16 kHz audio too", sink.levels.isNotEmpty())
        assertEquals(1, src48.releaseCalls.get())
    }

    @Test
    fun `the fallback continues through 44_1 kHz and 32 kHz`() {
        val src = FakeAudioSource(sampleRate = 44_100, generator = { i -> if (i < 25) tone(882, rate = 44_100, from = (i * 882).toInt()) else null })
        val factory = FakeSourceFactory(mapOf(44_100 to src))
        val c = capture(factory)
        runBlocking { c.start(null, 0, sink) }
        assertEquals(listOf(16_000, 48_000, 44_100), factory.opened.map { it.first })
        assertTrue(src.drained.await(5, TimeUnit.SECONDS))
        val n = stop(c).pcm.samples.size
        assertTrue("$n", Math.abs(n - 8_000) <= 2) // 0.5 s
    }

    @Test
    fun `discard counts converted samples`() {
        val src = FakeAudioSource(sampleRate = 48_000, generator = { i -> if (i < 50) tone(960, rate = 48_000, from = (i * 960).toInt()) else null })
        val c = capture(FakeSourceFactory(mapOf(16_000 to null, 48_000 to src)))
        runBlocking { c.start(null, 500, sink) } // half a second of 16 kHz audio
        assertTrue(src.drained.await(5, TimeUnit.SECONDS))
        assertEquals(8_000, stop(c).pcm.samples.size)
    }

    @Test
    fun `levels are reported once per 10 ms hop`() {
        val src = FakeAudioSource(generator = { i -> if (i < 50) tone(320, from = (i * 320).toInt()) else null })
        val c = single(src)
        runBlocking { c.start(null, 0, sink) }
        assertTrue(src.drained.await(5, TimeUnit.SECONDS))
        stop(c)
        assertEquals(100, sink.levels.size)
    }

    @Test
    fun `a sink that throws does not stop the recording`() {
        val throwing = object : com.opentalk.android.api.CaptureSink {
            override fun onLevel(level: Float) = throw IllegalStateException("ui bug")
            override fun onPcm(frame: ShortArray, count: Int) = throw IllegalStateException("ui bug")
        }
        val src = FakeAudioSource(generator = { i -> if (i < 10) tone(320, from = (i * 320).toInt()) else null })
        val c = single(src)
        runBlocking { c.start(null, 0, throwing) }
        assertTrue(src.drained.await(5, TimeUnit.SECONDS))
        assertEquals(3_200, stop(c).pcm.samples.size)
    }

    @Test
    fun `cancel while the microphone is still opening abandons the start and releases the late recorder`() {
        val gate = CountDownLatch(1)
        val src = FakeAudioSource().also { it.startGate = gate; it.feed(ramp(0)) }
        val c = single(src)
        val done = CountDownLatch(1)
        var thrown: Throwable? = null
        val t = Thread {
            try {
                runBlocking { c.start(null, 0, sink, timeoutMs = 20_000) }
            } catch (e: Throwable) {
                thrown = e
            }
            done.countDown()
        }
        t.start()
        waitFor(what = "start() to reach the recorder") { src.startCalls.get() == 1 }
        c.cancel()
        assertTrue("start returned at once", done.await(5, TimeUnit.SECONDS))
        assertEquals(null, thrown)
        assertFalse(c.isActive)
        gate.countDown()
        assertTrue(src.released.await(5, TimeUnit.SECONDS))
        Thread.sleep(50)
        assertEquals(1, src.releaseCalls.get())
        assertTrue(stop(c).pcm.isEmpty)
    }

    @Test
    fun `starting again releases the previous recorder`() {
        val a = FakeAudioSource(generator = { ramp(0) })
        val b = FakeAudioSource(generator = { ramp(0) })
        val sources = ArrayDeque(listOf(a, b))
        val c = capture(AudioSourceFactory { _, _ -> sources.removeFirst() })
        runBlocking { c.start(null, 0, sink) }
        runBlocking { c.start(null, 0, sink) }
        assertTrue(a.released.await(5, TimeUnit.SECONDS))
        assertEquals(1, a.releaseCalls.get())
        assertEquals(0, b.releaseCalls.get())
        assertTrue(c.isActive)
        stop(c)
        assertEquals(1, b.releaseCalls.get())
    }

    @Test
    fun `chunk size is 20 ms`() {
        assertEquals(320, AudioRecordCapture.chunkSamples(16_000))
        assertEquals(960, AudioRecordCapture.chunkSamples(48_000))
        assertEquals(882, AudioRecordCapture.chunkSamples(44_100))
        assertNotNull(AudioRecordCapture.FALLBACK_RATES)
        assertEquals(listOf(16_000, 48_000, 44_100, 32_000), AudioRecordCapture.FALLBACK_RATES.toList())
    }
}
