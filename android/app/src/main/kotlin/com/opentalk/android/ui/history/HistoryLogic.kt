package com.opentalk.android.ui.history

import com.opentalk.android.api.Registries
import com.opentalk.android.data.HistoryQuery
import com.opentalk.android.model.HistoryEntry
import com.opentalk.android.model.HistoryStatus
import com.opentalk.android.model.RetryInfo

/** The two retry buttons of the entry page. */
enum class RetryAction {
    /** FAILED row: "Retry transcription". */
    RETRY,

    /** DISCARDED row: "Recover recording". */
    RECOVER,
}

/** One list row, fully resolved so the composable only draws it. */
data class HistoryRow(
    val entry: HistoryEntry,
    val whenLabel: String,
    val meta: String,
)

/** Pure view logic of the History screens; filtering, stats and meta text all come from [HistoryQuery]. */
object HistoryLogic {
    /** Entries read when the page opens and per "Load older" step. */
    const val PAGE = 200

    /** Upper bound of what the list holds. */
    const val MAX_LOADED = 2000

    private val whitespace = Regex("\\s+")

    /** The entries to show: discarded rows only when asked for, filtered by the query (`histview::visible`). */
    fun visible(entries: List<HistoryEntry>, query: String, showDiscarded: Boolean): List<HistoryEntry> =
        HistoryQuery.visible(entries, query, showDiscarded).mapNotNull { entries.getOrNull(it) }

    /** "12 dictations · 1,204 words · avg 1.2 s · 2 failed" over [entries]. */
    fun statsLine(entries: List<HistoryEntry>): String = HistoryQuery.statsLine(HistoryQuery.stats(entries))

    fun rows(entries: List<HistoryEntry>, nowMs: Long, offsetOf: (Long) -> Long, reg: Registries): List<HistoryRow> =
        entries.map { HistoryRow(it, TimeFormat.whenLabel(it.ts, nowMs, offsetOf), HistoryQuery.metaLine(it, reg)) }

    /** "Load older" has something to read: the last read filled the page and the cap is not reached. */
    fun canLoadOlder(loaded: Int, limit: Int): Boolean = loaded >= limit && limit < MAX_LOADED

    /** One-line preview: whitespace collapsed. */
    fun oneLine(s: String): String = s.trim().replace(whitespace, " ")

    /** The preview text of a row, or null when the generic "Transcription failed." / "No transcript" applies. */
    fun preview(e: HistoryEntry): String? = when (e.status) {
        HistoryStatus.FAILED -> oneLine(e.error.orEmpty()).ifEmpty { null }
        else -> oneLine(e.text).ifEmpty { oneLine(e.raw) }.ifEmpty { null }
    }

    /**
     * The retry button of the entry page: shown EXACTLY when the controller's retry slot holds this row's audio
     * (`retryInfo.entryId == entry.id`). FAILED rows retry the transcription, DISCARDED rows recover the recording.
     */
    fun retryAction(entry: HistoryEntry, info: RetryInfo?): RetryAction? {
        if (info == null || info.entryId != entry.id) return null
        return if (entry.status == HistoryStatus.DISCARDED) RetryAction.RECOVER else RetryAction.RETRY
    }
}
