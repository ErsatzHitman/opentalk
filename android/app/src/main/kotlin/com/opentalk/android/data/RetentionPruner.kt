package com.opentalk.android.data

import com.opentalk.android.api.ConfigRepository
import com.opentalk.android.api.HistoryStore
import com.opentalk.android.util.OtLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Enforces the history retention setting for as long as the process lives (desktop `host.rs`: at startup, on a repeating
 * timer and when the retention changes). It prunes once at [start], again whenever `historyRetentionDays` changes, and
 * every [intervalMs] after that. `0` keeps everything ([HistoryStore.prune] ignores it). Runs in the caller's app-scoped
 * [scope], so leaving a screen never cancels it.
 */
class RetentionPruner(
    private val scope: CoroutineScope,
    private val config: ConfigRepository,
    private val history: HistoryStore,
    private val intervalMs: Long = DAY_MS / 4,
) {
    fun start(): Job = scope.launch {
        config.config.map { it.historyRetentionDays }.distinctUntilChanged().collectLatest { days ->
            while (true) {
                pruneOnce(days)
                delay(intervalMs)
            }
        }
    }

    private suspend fun pruneOnce(days: Int) {
        if (days <= 0) return
        try {
            history.prune(days)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            OtLog.w(TAG, "history prune failed: ${e.javaClass.simpleName}")
        }
    }

    private companion object {
        const val TAG = "RetentionPruner"
        const val DAY_MS = 24L * 60 * 60 * 1000
    }
}
