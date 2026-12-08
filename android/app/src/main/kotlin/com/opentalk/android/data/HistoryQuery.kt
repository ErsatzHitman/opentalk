package com.opentalk.android.data

import com.opentalk.android.api.Registries
import com.opentalk.android.model.HistoryEntry
import com.opentalk.android.model.HistoryStatus
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale

data class HistoryStats(val dictations: Int, val failed: Int, val words: Int, val avgLatencyMs: Long?)

/**
 * Pure port of `core/histview.rs`: filtering, stats and the number / meta formatting the History screen shows. No
 * Android, no file access. API frozen by PLAN 4.11.
 */
object HistoryQuery {
    private val whitespace = Regex("\\s+")

    /** Lower-cased words of a search query (`query_words`). */
    fun queryWords(query: String): List<String> =
        query.trim().split(whitespace).filter { it.isNotEmpty() }.map { it.lowercase(Locale.ROOT) }

    /**
     * Whether [e] contains every one of [words] (from [queryWords]) in its text, raw transcript, original (pre-rewrite)
     * text, app, provider, model or error, ignoring case. No words match everything (`histview::matches`).
     */
    fun matches(e: HistoryEntry, words: List<String>): Boolean {
        if (words.isEmpty()) return true
        val hay = listOf(e.text, e.raw, e.original.orEmpty(), e.appName.orEmpty(), e.provider, e.model, e.error.orEmpty())
            .joinToString(" ")
            .lowercase(Locale.ROOT)
        return words.all { hay.contains(it.lowercase(Locale.ROOT)) }
    }

    /** Indexes of the entries to show: discarded rows only when asked for, then the query filter (`visible`). */
    fun visible(entries: List<HistoryEntry>, query: String, showDiscarded: Boolean): List<Int> {
        val words = queryWords(query)
        return entries.indices.filter { i ->
            val e = entries[i]
            (showDiscarded || e.status != HistoryStatus.DISCARDED) && matches(e, words)
        }
    }

    fun wordCount(s: String): Int = s.trim().split(whitespace).count { it.isNotEmpty() }

    /** Only successful rows count as dictations; failed rows are counted apart; discarded rows are ignored. */
    fun stats(entries: List<HistoryEntry>): HistoryStats {
        var dictations = 0
        var failed = 0
        var words = 0
        var latencySum = 0L
        var latencyN = 0L
        for (e in entries) {
            when (e.status) {
                HistoryStatus.OK -> {
                    dictations++
                    words += wordCount(e.text)
                    if (e.latencyMs > 0) {
                        latencySum += e.latencyMs
                        latencyN++
                    }
                }
                HistoryStatus.FAILED -> failed++
                HistoryStatus.DISCARDED -> Unit
            }
        }
        return HistoryStats(dictations, failed, words, if (latencyN > 0) latencySum / latencyN else null)
    }

    /** "12 dictations · 1,204 words · avg 1.2 s · 2 failed" (parts that do not apply are skipped). */
    fun statsLine(s: HistoryStats): String {
        val parts = mutableListOf<String>()
        parts += "${thousands(s.dictations)} ${if (s.dictations == 1) "dictation" else "dictations"}"
        parts += "${thousands(s.words)} ${if (s.words == 1) "word" else "words"}"
        s.avgLatencyMs?.let { parts += "avg ${formatLatency(it)}" }
        if (s.failed > 0) parts += "${thousands(s.failed)} failed"
        return parts.joinToString(" · ")
    }

    /** "840 ms", "1.5 s", "12 s". Rounds half to even on the exact binary value, like Rust's `{:.1}` / `{:.0}`. */
    fun formatLatency(ms: Long): String = when {
        ms >= 10_000 -> "${seconds(ms, 0)} s"
        ms >= 1_000 -> "${seconds(ms, 1)} s"
        else -> "$ms ms"
    }

    private fun seconds(ms: Long, scale: Int): String =
        BigDecimal(ms.toDouble() / 1000.0).setScale(scale, RoundingMode.HALF_EVEN).toPlainString()

    /** "1,234" style thousands grouping. */
    fun thousands(n: Int): String {
        val digits = Math.abs(n.toLong()).toString()
        val sb = StringBuilder()
        if (n < 0) sb.append('-')
        for ((i, c) in digits.withIndex()) {
            if (i > 0 && (digits.length - i) % 3 == 0) sb.append(',')
            sb.append(c)
        }
        return sb.toString()
    }

    /** "OpenAI · gpt-4o-mini-transcribe · 840 ms" (empty parts are skipped). */
    fun metaLine(e: HistoryEntry, reg: Registries): String {
        val provider = reg.stt.firstOrNull { it.name.equals(e.provider, ignoreCase = true) || it.id.equals(e.provider, ignoreCase = true) }
            ?.name ?: e.provider
        val parts = mutableListOf<String>()
        if (provider.isNotEmpty()) parts += provider
        if (e.model.isNotEmpty()) parts += e.model
        if (e.latencyMs > 0) parts += formatLatency(e.latencyMs)
        return parts.joinToString(" · ")
    }
}
