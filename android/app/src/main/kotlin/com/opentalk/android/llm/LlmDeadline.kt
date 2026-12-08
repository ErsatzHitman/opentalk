package com.opentalk.android.llm

import com.opentalk.android.model.LlmError
import com.opentalk.android.model.LlmException

/** Wall-clock budget shared by every request one completion makes (desktop `enterprise::Deadline`). */
class LlmDeadline(totalMs: Long, private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L }) {
    private val endMs = nowMs() + totalMs

    /** Time left in ms, or `Timeout` once spent. */
    fun remainingMs(): Long {
        val left = endMs - nowMs()
        if (left <= 0) throw LlmException(LlmError.Timeout)
        return left
    }
}
