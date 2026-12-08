package com.opentalk.android.api

import com.opentalk.android.model.HistoryEntry
import kotlinx.coroutines.flow.SharedFlow

interface HistoryStore {
    val changes: SharedFlow<Unit>
    fun nextId(): Long
    suspend fun append(entry: HistoryEntry)
    suspend fun find(id: Long): HistoryEntry?

    /** Newest first, sorted by (ts, id) desc. */
    suspend fun load(limit: Int = 2000): List<HistoryEntry>
    suspend fun search(query: String, includeDiscarded: Boolean, limit: Int = 2000): List<HistoryEntry>
    suspend fun recentOk(n: Int): List<HistoryEntry>
    suspend fun delete(id: Long)
    suspend fun clear()
    suspend fun prune(retentionDays: Int)
}
