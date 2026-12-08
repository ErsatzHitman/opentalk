package com.opentalk.android.audio

import com.opentalk.android.model.SAMPLE_RATE
import com.opentalk.android.model.SILENCE_PROBE_MS

/**
 * Detects a recorder the OS silenced (PLAN 9 "Silence probe"). Android zero-fills, instead of throwing, a recorder
 * started by a process that is not currently allowed to record; the first [probeSamples] samples (after the leading
 * discard) are inspected: one non-zero sample proves the stream is live ([State.AUDIO]); a full probe window of exact
 * zeros, or [markClientSilenced] (`AudioRecordingConfiguration.isClientSilenced`), gives [State.SILENCED].
 *
 * Pure; the verdict is sticky, so the owner reports `onSilenced` exactly once.
 */
class SilenceProbe(private val probeSamples: Int = (SILENCE_PROBE_MS * SAMPLE_RATE / 1000).toInt()) {
    enum class State { PENDING, AUDIO, SILENCED }

    var state: State = State.PENDING
        private set
    private var seen = 0

    /** Feeds [count] samples of [frame]; returns the (possibly new) state. */
    fun push(frame: ShortArray, count: Int): State {
        if (state != State.PENDING) return state
        for (i in 0 until count) {
            if (frame[i].toInt() != 0) {
                state = State.AUDIO
                return state
            }
        }
        seen += count
        if (seen >= probeSamples) state = State.SILENCED
        return state
    }

    /** The OS reports this client as silenced. No effect once the stream proved live. */
    fun markClientSilenced(): State {
        if (state == State.PENDING) state = State.SILENCED
        return state
    }

    /** Samples inspected so far (zeros only while pending). */
    val inspected: Int get() = seen
}
