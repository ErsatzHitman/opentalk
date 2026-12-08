package com.opentalk.android.engine

import com.opentalk.android.model.PcmAudio
import com.opentalk.android.model.RetryInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** The audio of the last failed or discarded dictation, held for exactly one retry. */
class HeldAudio(
    val audio: PcmAudio,
    val speechMs: Long,
    /** The FAILED / DISCARDED history row this audio belongs to (null when no row was written). */
    val entryId: Long?,
    val discarded: Boolean,
    val ticket: PrivacyGate.Ticket,
)

/**
 * Holds the audio of the last failed or discarded dictation for exactly one retry, keyed by the history entry id
 * (PLAN 6.2). [info] mirrors it for `DictationController.retryInfo`. The slot is cleared by: successful delivery,
 * `keepFailedAudio` turned off, privacy epoch revoked, a newer failure or discard. Thread-safe.
 */
class RetrySlot {
    private val lock = Any()
    private var held: HeldAudio? = null
    private val flow = MutableStateFlow<RetryInfo?>(null)

    /** Null while the slot is empty. */
    val info: StateFlow<RetryInfo?> = flow

    /** Replaces whatever the slot held (a newer failure wins). */
    fun put(item: HeldAudio) {
        synchronized(lock) {
            held = item
            flow.value = RetryInfo(item.entryId, item.discarded)
        }
    }

    /** The current content without removing it; a revoked ticket empties the slot. */
    fun peek(): HeldAudio? = synchronized(lock) {
        val h = held ?: return null
        if (!h.ticket.keepsAudio()) {
            clearLocked()
            return null
        }
        h
    }

    /** Removes and returns the audio, or null when the slot is empty or its privacy ticket was revoked. */
    fun take(): HeldAudio? = synchronized(lock) {
        val h = held ?: return null
        clearLocked()
        if (h.ticket.keepsAudio()) h else null
    }

    fun clear() {
        synchronized(lock) { clearLocked() }
    }

    private fun clearLocked() {
        held = null
        flow.value = null
    }
}
