package com.opentalk.android.audio

/** The helper did not deliver within the deadline ([StartGate.run]). */
class StartTimeoutException(val timeoutMs: Long) : Exception("microphone did not start within ${timeoutMs / 1000} s")

/** [StartGate.abandon] was called while the caller was waiting. */
class StartAbandonedException : Exception("start abandoned")

/** The helper thread could not be created. */
class StartSpawnException(cause: Throwable) : Exception("cannot spawn the microphone thread: ${cause.javaClass.simpleName}", cause)

/**
 * Pure port of `dictation.rs` `start_with_timeout` (lines 213-262): runs [starter] on a helper thread (`rec-open`) and
 * waits at most [timeoutMs] for it. A blocking `AudioRecord.startRecording()` cannot be interrupted by a coroutine
 * timeout, so the caller is released at the deadline instead:
 *
 *  - timely success: the value is returned;
 *  - [starter] threw: that exception is rethrown unchanged;
 *  - deadline passed: [StartTimeoutException] at once, the slot is marked abandoned, and if [starter] succeeds later the
 *    late value goes to [discard] on the helper thread (never to the caller), so a recorder that comes up late is
 *    stopped and released instead of left running; a late failure is ignored;
 *  - a result that lands exactly at the deadline still counts;
 *  - [abandon] was called (the dictation was cancelled while the microphone was still opening): the waiter gets
 *    [StartAbandonedException] at once and a late recorder is discarded exactly like after a timeout;
 *  - the waiting thread was interrupted (coroutine cancellation through `runInterruptible`): the slot is abandoned the
 *    same way and the [InterruptedException] propagates.
 *
 * One helper thread per [run], and it ends when [starter] returns. [run] may be called once per instance.
 */
class StartGate<T : Any>(
    private val timeoutMs: Long,
    private val starter: () -> T,
    private val discard: (T) -> Unit,
    private val threadName: String = "rec-open",
) {
    private val lock = Object()
    private var result: Result<T>? = null
    private var abandoned = false
    private var used = false

    /** Blocks the caller for at most [timeoutMs]. */
    fun run(): T {
        synchronized(lock) {
            check(!used) { "StartGate.run() may be called once" }
            used = true
        }
        try {
            Thread({ helper() }, threadName).start()
        } catch (t: Throwable) { // OutOfMemoryError / "unable to create native thread"
            throw StartSpawnException(t)
        }
        val deadline = System.nanoTime() + timeoutMs.coerceAtLeast(0) * 1_000_000L
        synchronized(lock) {
            try {
                while (result == null && !abandoned) {
                    val leftMs = (deadline - System.nanoTime()) / 1_000_000L
                    if (leftMs <= 0) break
                    lock.wait(leftMs)
                }
            } catch (e: InterruptedException) {
                // runInterruptible cancelled the caller: do not deliver anything to it.
                val late = result
                if (late == null) abandoned = true else late.getOrNull()?.let { discardQuietly(it) }
                throw e
            }
            val r = result
            if (r == null) {
                if (abandoned) throw StartAbandonedException()
                abandoned = true
                throw StartTimeoutException(timeoutMs)
            }
            return r.getOrThrow()
        }
    }

    /** Releases a waiting [run] at once; whatever the helper produces from now on goes to `discard`. */
    fun abandon() {
        synchronized(lock) {
            if (result == null) abandoned = true
            lock.notifyAll()
        }
    }

    private fun helper() {
        val outcome = runCatching(starter)
        val dropped: T? = synchronized(lock) {
            if (abandoned) {
                outcome.getOrNull()
            } else {
                result = outcome
                lock.notifyAll()
                null
            }
        }
        // Outside the lock: stopping a recorder can take a while and must not block the waiter.
        dropped?.let { discardQuietly(it) }
    }

    private fun discardQuietly(value: T) {
        try {
            discard(value)
        } catch (_: Throwable) {
            // a recorder that refuses to stop has nowhere to report to; the caller already moved on
        }
    }
}
