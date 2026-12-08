package com.opentalk.android.ondevice

import com.opentalk.android.model.SttErrorCode
import com.opentalk.android.model.SttException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout

/**
 * Event bookkeeping of one `SpeechRecognizer` session, free of the framework so it is unit-tested. The listener
 * forwards its callbacks here (main thread); the suspending side reads [awaitText] from any thread.
 *
 *  - [onEnded] fires exactly once, on the first of end-of-speech / results / error (the LIVE engine ended by itself);
 *  - the final outcome (text or [SttException]) is set exactly once; later events are ignored.
 */
internal class RecognitionState(
    private val onEnded: () -> Unit = {},
    private val onLevel: (Float) -> Unit = {},
) {
    private sealed interface Outcome {
        class Text(val text: String) : Outcome
        class Failure(val error: SttException) : Outcome
    }

    private val ended = AtomicBoolean(false)
    private val outcome = CompletableDeferred<Outcome>()
    private val ready = CompletableDeferred<Unit>()
    private val segments = mutableListOf<String>()

    val hasEnded: Boolean get() = ended.get()
    val hasOutcome: Boolean get() = outcome.isCompleted

    fun onReadyForSpeech() {
        ready.complete(Unit)
    }

    fun onRms(rmsDb: Float) {
        if (!ended.get()) onLevel(OnDeviceMapping.rmsDbToLevel(rmsDb))
    }

    fun onEndOfSpeech() = fireEnded()

    fun onResults(results: List<String>?) {
        outcome.complete(Outcome.Text(OnDeviceMapping.bestText(results)))
        fireEnded()
    }

    /** One finished segment of a segmented session (`EXTRA_SEGMENTED_SESSION`): collected, not final yet. */
    fun onSegmentResults(results: List<String>?) {
        val t = OnDeviceMapping.bestText(results)
        if (t.isNotEmpty()) synchronized(segments) { segments += t }
    }

    /** The segmented session is over: the outcome is every segment, in order. */
    fun onEndOfSegmentedSession() {
        outcome.complete(Outcome.Text(synchronized(segments) { OnDeviceMapping.joinSegments(segments) }))
        fireEnded()
    }

    fun onError(code: Int) {
        // A segmented session can end with "no match" for its trailing silence; the segments before it are the result.
        val collected = synchronized(segments) { OnDeviceMapping.joinSegments(segments) }
        if (collected.isNotEmpty() &&
            (code == OnDeviceMapping.ERROR_NO_MATCH || code == OnDeviceMapping.ERROR_SPEECH_TIMEOUT)
        ) {
            outcome.complete(Outcome.Text(collected))
            fireEnded()
            return
        }
        outcome.complete(Outcome.Failure(OnDeviceMapping.mapError(code)))
        ready.complete(Unit) // a recognizer that failed at once must not keep startLive waiting
        fireEnded()
    }

    /** The session was torn down by us: waiters fail with CANCELLED and [onEnded] is not called. */
    fun cancel() {
        ended.set(true)
        outcome.complete(Outcome.Failure(SttException(SttErrorCode.CANCELLED, "Speech recognition was cancelled.")))
        ready.complete(Unit)
    }

    /** Waits until the recognizer is listening (or has already failed / ended); false on [timeoutMs]. */
    suspend fun awaitReady(timeoutMs: Long): Boolean = try {
        withTimeout(timeoutMs) { ready.await() }
        true
    } catch (_: TimeoutCancellationException) {
        false
    }

    /** The recognized text; throws [SttException] for a recognizer error, or TIMEOUT after [timeoutMs]. */
    suspend fun awaitText(timeoutMs: Long): String {
        val o = try {
            withTimeout(timeoutMs) { outcome.await() }
        } catch (_: TimeoutCancellationException) {
            throw SttException(SttErrorCode.TIMEOUT, "Speech recognition timed out.", "no result within $timeoutMs ms")
        }
        return when (o) {
            is Outcome.Text -> o.text
            is Outcome.Failure -> throw o.error
        }
    }

    private fun fireEnded() {
        if (ended.compareAndSet(false, true)) onEnded()
    }
}
