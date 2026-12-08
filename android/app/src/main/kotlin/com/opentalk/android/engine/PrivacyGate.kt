package com.opentalk.android.engine

import com.opentalk.android.api.HistoryStore
import com.opentalk.android.data.ClearTracking
import com.opentalk.android.model.HistoryEntry
import com.opentalk.android.model.OtConfig
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Live privacy policy shared with the dictation jobs, port of `app/privacy.rs` (PLAN 6.2). A job takes a [Ticket]
 * when it starts; turning `history_enabled` or `keep_failed_audio` off bumps an epoch, so an in-flight job can
 * neither write history nor keep audio even if the setting is turned back on. Clearing the history bumps the history
 * epoch. Revocation ([update], [clearHistory]) and writes ([Ticket.append]) use the same lock, so once a setting
 * change or clear has completed, an older job cannot save data using its stale config.
 *
 * [current] is read on every access, so the gate follows the live config even when the collector that calls
 * [update] has not run yet. [clearEpoch] lets a history store that is cleared behind the gate's back (the History
 * screen calls `HistoryStore.clear()` directly) invalidate older tickets too.
 */
class PrivacyGate(
    private val current: () -> OtConfig,
    private val clearEpoch: () -> Long = { 0L },
) {
    private val state = Any()
    private val writeLock = Mutex()
    private var history: Boolean
    private var failedAudio: Boolean
    private var historyEpoch = 0L
    private var audioEpoch = 0L

    init {
        val cfg = current()
        history = cfg.historyEnabled
        failedAudio = cfg.keepFailedAudio
    }

    /** Applies [cfg]; suspends while a write that already started finishes. */
    suspend fun update(cfg: OtConfig) {
        writeLock.withLock { refresh(cfg) }
    }

    /** Bumps the history epoch and runs [clear] under the write lock. */
    suspend fun clearHistory(clear: suspend () -> Unit) {
        writeLock.withLock {
            synchronized(state) { historyEpoch++ }
            clear()
        }
    }

    fun ticket(): Ticket {
        refresh(current())
        return synchronized(state) {
            Ticket(historyEpoch, audioEpoch, history, failedAudio, clearEpoch())
        }
    }

    private fun refresh(cfg: OtConfig) {
        synchronized(state) {
            if (history && !cfg.historyEnabled) historyEpoch++
            if (failedAudio && !cfg.keepFailedAudio) audioEpoch++
            history = cfg.historyEnabled
            failedAudio = cfg.keepFailedAudio
        }
    }

    inner class Ticket internal constructor(
        private val historyEpoch: Long,
        private val audioEpoch: Long,
        private val history: Boolean,
        private val failedAudio: Boolean,
        private val clearEpochAtIssue: Long,
    ) {
        /** Runs [write] under the lock only while history is still allowed for this ticket; true when it ran. */
        suspend fun append(write: suspend () -> Unit): Boolean = writeLock.withLock {
            refresh(current())
            val allowed = synchronized(state) {
                history && this@PrivacyGate.history && historyEpoch == this@PrivacyGate.historyEpoch &&
                    clearEpochAtIssue == clearEpoch()
            }
            if (allowed) write()
            allowed
        }

        /**
         * Writes [entry] to [store] while history is still allowed for this ticket; true when it was written. When the
         * store is [ClearTracking] the clear-epoch check runs under the store's own lock, so a `clear()` that races
         * this write cannot leave the older job's row behind.
         */
        suspend fun append(store: HistoryStore, entry: HistoryEntry): Boolean = writeLock.withLock {
            refresh(current())
            val allowed = synchronized(state) {
                history && this@PrivacyGate.history && historyEpoch == this@PrivacyGate.historyEpoch
            }
            if (!allowed) return@withLock false
            if (store is ClearTracking) {
                store.appendIfNotCleared(entry, clearEpochAtIssue)
            } else {
                if (clearEpochAtIssue != clearEpoch()) return@withLock false
                store.append(entry)
                true
            }
        }

        /** Whether this job may still keep audio for a retry. */
        fun keepsAudio(): Boolean {
            refresh(current())
            return synchronized(state) {
                failedAudio && this@PrivacyGate.failedAudio && audioEpoch == this@PrivacyGate.audioEpoch
            }
        }
    }
}
