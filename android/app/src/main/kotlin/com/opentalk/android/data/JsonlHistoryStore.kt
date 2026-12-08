package com.opentalk.android.data

import com.opentalk.android.api.HistoryStore
import com.opentalk.android.model.HistoryEntry
import com.opentalk.android.model.HistoryStatus
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/** `filesDir/history.jsonl` (Package 5). The P0 stub keeps entries in memory only. */
@Suppress("unused") // P0 stub: the directory is used by Package 5
class JsonlHistoryStore(private val filesDir: File) : HistoryStore {
    private val entries = ArrayList<HistoryEntry>()
    private val ids = AtomicLong(0)
    private val changed = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    override val changes: SharedFlow<Unit> = changed

    override fun nextId(): Long = ids.incrementAndGet()

    override suspend fun append(entry: HistoryEntry) {
        synchronized(entries) { entries += entry }
        changed.tryEmit(Unit)
    }

    override suspend fun find(id: Long): HistoryEntry? = synchronized(entries) { entries.firstOrNull { it.id == id } }

    override suspend fun load(limit: Int): List<HistoryEntry> = synchronized(entries) {
        entries.sortedWith(compareByDescending<HistoryEntry> { it.ts }.thenByDescending { it.id }).take(limit)
    }

    override suspend fun search(query: String, includeDiscarded: Boolean, limit: Int): List<HistoryEntry> =
        load(limit).filter { includeDiscarded || it.status != HistoryStatus.DISCARDED }

    override suspend fun recentOk(n: Int): List<HistoryEntry> = load(Int.MAX_VALUE).filter { it.status == HistoryStatus.OK }.take(n)

    override suspend fun delete(id: Long) {
        synchronized(entries) { entries.removeAll { it.id == id } }
        changed.tryEmit(Unit)
    }

    override suspend fun clear() {
        synchronized(entries) { entries.clear() }
        changed.tryEmit(Unit)
    }

    override suspend fun prune(retentionDays: Int) {}
}
