package com.opentalk.android.audio

import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Scriptable [AudioSource]. Chunks come from [generator] (called with the chunk index; null = no more data, further
 * reads block like a quiet microphone) and from [queue] (chunks or negative error codes pushed by the test).
 * [startGate] blocks `start()` like a stuck audio HAL.
 */
class FakeAudioSource(
    override val sampleRate: Int = 16_000,
    override val silenceProbeApplies: Boolean = true,
    private val generator: ((Long) -> ShortArray?)? = null,
) : AudioSource {
    val queue = LinkedBlockingQueue<Any>()
    val startCalls = AtomicInteger()
    val stopCalls = AtomicInteger()
    val releaseCalls = AtomicInteger()
    val released = CountDownLatch(1)
    val drained = CountDownLatch(1) // the generator ran dry and a read is now waiting
    val firstReadDone = CountDownLatch(1)

    @Volatile var startGate: CountDownLatch? = null
    @Volatile var startFailure: Throwable? = null
    @Volatile var clientSilenced = false
    @Volatile private var stopped = false
    @Volatile private var generatorDone = false
    private var index = 0L

    override fun start() {
        startCalls.incrementAndGet()
        startGate?.await()
        startFailure?.let { throw it }
    }

    override fun read(buffer: ShortArray, offset: Int, size: Int): Int {
        while (!stopped) {
            val queued = queue.poll()
            if (queued != null) {
                firstReadDone.countDown()
                return deliver(queued, buffer, offset, size)
            }
            val g = generator
            if (g != null && !generatorDone) {
                val chunk = g(index++)
                if (chunk != null) {
                    firstReadDone.countDown()
                    return deliver(chunk, buffer, offset, size)
                }
                generatorDone = true
            }
            if (g == null || generatorDone) {
                drained.countDown()
                val late = queue.poll(2, TimeUnit.MILLISECONDS) // a quiet microphone: wait for the test to push more
                if (late != null) return deliver(late, buffer, offset, size)
            }
        }
        return AudioSource.ERROR_INVALID_OPERATION
    }

    private fun deliver(item: Any, buffer: ShortArray, offset: Int, size: Int): Int = when (item) {
        is Int -> item
        is ShortArray -> {
            val n = minOf(item.size, size)
            System.arraycopy(item, 0, buffer, offset, n)
            n
        }
        else -> error("bad item")
    }

    override fun stop() {
        stopCalls.incrementAndGet()
        stopped = true
    }

    override fun release() {
        stopped = true
        releaseCalls.incrementAndGet()
        released.countDown()
    }

    override fun isClientSilenced(): Boolean = clientSilenced

    fun feed(chunk: ShortArray) = queue.put(chunk)
    fun feedError(code: Int) = queue.put(code)
}

/** [AudioSourceFactory] over a rate -> source table; records every open attempt. */
class FakeSourceFactory(private val byRate: Map<Int, AudioSource?>, private val failure: Throwable? = null) : AudioSourceFactory {
    val opened = java.util.concurrent.CopyOnWriteArrayList<Pair<Int, Int?>>()
    override fun open(rate: Int, deviceId: Int?): AudioSource? {
        opened += rate to deviceId
        failure?.let { throw it }
        return byRate[rate]
    }
}

/** Polls [cond] for up to [timeoutMs]. */
fun waitFor(timeoutMs: Long = 5_000, what: String = "condition", cond: () -> Boolean) {
    val end = System.nanoTime() + timeoutMs * 1_000_000
    while (!cond()) {
        if (System.nanoTime() > end) throw AssertionError("timed out waiting for $what")
        Thread.sleep(2)
    }
}
