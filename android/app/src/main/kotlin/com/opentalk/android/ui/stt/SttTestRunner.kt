package com.opentalk.android.ui.stt

import com.opentalk.android.api.SttService
import com.opentalk.android.model.Clock
import com.opentalk.android.model.OtConfig
import com.opentalk.android.model.SttException
import com.opentalk.android.ui.SampleLoader
import com.opentalk.android.util.OtLog
import kotlinx.coroutines.CancellationException

/** Result of a "Test transcription" run. */
sealed interface SttTestOutcome {
    /** [text] is the transcript of the bundled sample, not user speech. */
    data class Ok(val text: String, val latencyMs: Long) : SttTestOutcome

    /** [message] is the provider's user message, or null when the failure has none (the UI shows a generic one). */
    data class Err(val message: String?) : SttTestOutcome
}

/** Runs the bundled sample through `SttService.testSample` and times it (desktop `run_stt_sample`). */
class SttTestRunner(
    private val stt: SttService,
    private val sample: SampleLoader,
    private val clock: Clock,
) {
    suspend fun run(cfg: OtConfig): SttTestOutcome {
        return try {
            val wav = sample.load()
            val started = clock.nowMs()
            val transcript = stt.testSample(cfg, wav)
            SttTestOutcome.Ok(transcript.text, (clock.nowMs() - started).coerceAtLeast(0))
        } catch (e: CancellationException) {
            throw e
        } catch (e: SttException) {
            SttTestOutcome.Err(e.userMessage.ifBlank { null })
        } catch (e: Exception) {
            // Class name only: an exception message could carry request details.
            OtLog.w(TAG, "STT sample test failed: ${e.javaClass.simpleName}")
            SttTestOutcome.Err(null)
        }
    }

    private companion object {
        const val TAG = "SttTest"
    }
}
