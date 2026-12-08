package com.opentalk.android.testing

import com.opentalk.android.api.HistoryStore
import com.opentalk.android.model.HistoryEntry
import com.opentalk.android.model.HistoryStatus
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow

/** In-memory [HistoryStore] with the documented ordering (newest first by (ts, id) desc). */
class FakeHistoryStore(initial: List<HistoryEntry> = emptyList()) : HistoryStore {
    private val entries = initial.toMutableList()
    private val changed = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    private var counter = (initial.maxOfOrNull { it.id } ?: 0L)

    override val changes: SharedFlow<Unit> = changed

    override fun nextId(): Long = ++counter

    override suspend fun append(entry: HistoryEntry) {
        entries += entry
        changed.tryEmit(Unit)
    }

    override suspend fun find(id: Long): HistoryEntry? = entries.firstOrNull { it.id == id }

    override suspend fun load(limit: Int): List<HistoryEntry> =
        entries.sortedWith(compareByDescending<HistoryEntry> { it.ts }.thenByDescending { it.id }).take(limit)

    override suspend fun search(query: String, includeDiscarded: Boolean, limit: Int): List<HistoryEntry> {
        val words = query.lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        return load(Int.MAX_VALUE)
            .filter { includeDiscarded || it.status != HistoryStatus.DISCARDED }
            .filter { e -> words.all { w -> listOf(e.text, e.raw, e.original.orEmpty(), e.appName.orEmpty(), e.provider).any { it.lowercase().contains(w) } } }
            .take(limit)
    }

    override suspend fun recentOk(n: Int): List<HistoryEntry> = load(Int.MAX_VALUE).filter { it.status == HistoryStatus.OK }.take(n)

    override suspend fun delete(id: Long) {
        entries.removeAll { it.id == id }
        changed.tryEmit(Unit)
    }

    override suspend fun clear() {
        entries.clear()
        changed.tryEmit(Unit)
    }

    override suspend fun prune(retentionDays: Int) {}
}
