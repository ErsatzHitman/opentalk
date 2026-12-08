package com.opentalk.android.data

import com.opentalk.android.api.Registries
import com.opentalk.android.model.HistoryEntry

data class HistoryStats(val dictations: Int, val failed: Int, val words: Int, val avgLatencyMs: Long?)

/** Pure port of `core/histview.rs` (Package 5). API frozen by PLAN 4.11; the P0 stub bodies are neutral. */
@Suppress("UNUSED_PARAMETER") // P0 stub bodies ignore most arguments
object HistoryQuery {
    private val whitespace = Regex("\\s+")

    fun queryWords(query: String): List<String> = query.trim().split(whitespace).filter { it.isNotEmpty() }

    /** Every word in text, raw, original, app name or provider (histview::matches). */
    fun matches(e: HistoryEntry, words: List<String>): Boolean = true

    /** Indexes. */
    fun visible(entries: List<HistoryEntry>, query: String, showDiscarded: Boolean): List<Int> = entries.indices.toList()

    fun wordCount(s: String): Int = s.trim().split(whitespace).count { it.isNotEmpty() }

    fun stats(entries: List<HistoryEntry>): HistoryStats = HistoryStats(0, 0, 0, null)

    /** "12 dictations \u00b7 1,204 words \u00b7 avg 1.2 s \u00b7 2 failed". */
    fun statsLine(s: HistoryStats): String = ""

    fun formatLatency(ms: Long): String = "$ms ms"

    fun thousands(n: Int): String = n.toString()

    /** "OpenAI \u00b7 gpt-4o-mini-transcribe \u00b7 840 ms". */
    fun metaLine(e: HistoryEntry, reg: Registries): String = ""
}
