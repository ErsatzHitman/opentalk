package com.opentalk.android.ui.history

import java.time.Instant
import java.time.ZoneId
import java.util.Locale

/**
 * "Yesterday 14:05" style timestamps: a port of desktop `core/timefmt.rs`. The calendar maths is pure; the UTC
 * offset in force at a timestamp comes from the caller (`offsetOf`, seconds to add to UTC), which keeps every
 * function deterministic in tests. [systemOffsetOf] is the production supplier.
 */
object TimeFormat {
    private val MONTHS = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

    /** Calendar fields of a local timestamp. */
    data class Civil(val year: Int, val month: Int, val day: Int, val hour: Int, val minute: Int)

    /** Days since 1970-01-01 to (year, month, day) (Howard Hinnant's civil_from_days). */
    fun civilFromDays(days: Long): Triple<Int, Int, Int> {
        val z = days + 719_468
        val era = Math.floorDiv(z, 146_097L)
        val doe = Math.floorMod(z, 146_097L)
        val yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365
        val y = yoe + era * 400
        val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
        val mp = (5 * doy + 2) / 153
        val d = (doy - (153 * mp + 2) / 5 + 1).toInt()
        val m = (if (mp < 10) mp + 3 else mp - 9).toInt()
        return Triple((y + if (m <= 2) 1 else 0).toInt(), m, d)
    }

    /** Fields of [tsMs] (unix ms) shifted by [offsetSecs] (local = UTC + offset). */
    fun civil(tsMs: Long, offsetSecs: Long): Civil {
        val secs = Math.floorDiv(tsMs, 1000L) + offsetSecs
        val days = Math.floorDiv(secs, 86_400L)
        val rem = Math.floorMod(secs, 86_400L)
        val (year, month, day) = civilFromDays(days)
        return Civil(year, month, day, (rem / 3600).toInt(), ((rem % 3600) / 60).toInt())
    }

    /** Local day number (days since the epoch in local time). */
    fun dayNumber(tsMs: Long, offsetSecs: Long): Long = Math.floorDiv(Math.floorDiv(tsMs, 1000L) + offsetSecs, 86_400L)

    /** "14:05" (24 h). */
    fun clock(tsMs: Long, offsetSecs: Long): String {
        val c = civil(tsMs, offsetSecs)
        return hhmm(c)
    }

    /** ASCII digits regardless of the device locale (the desktop original is ASCII). */
    private fun hhmm(c: Civil): String = String.format(Locale.ROOT, "%02d:%02d", c.hour, c.minute)

    /** "Oct 9, 2026, 14:05". */
    fun full(tsMs: Long, offsetSecs: Long): String {
        val c = civil(tsMs, offsetSecs)
        return "${MONTHS[c.month - 1]} ${c.day}, ${c.year}, ${hhmm(c)}"
    }

    /**
     * Compact "when" for list rows: "14:05" today, "Yesterday 14:05", "Oct 2, 14:05" this year,
     * "Oct 2, 2025, 14:05" before that.
     */
    fun whenLabel(tsMs: Long, nowMs: Long, offsetOf: (Long) -> Long): String {
        val off = offsetOf(tsMs)
        val nowOff = offsetOf(nowMs)
        val clock = clock(tsMs, off)
        return when (dayNumber(nowMs, nowOff) - dayNumber(tsMs, off)) {
            0L -> clock
            1L -> "Yesterday $clock"
            else -> {
                val c = civil(tsMs, off)
                val month = MONTHS[c.month - 1]
                if (c.year == civil(nowMs, nowOff).year) "$month ${c.day}, $clock" else "$month ${c.day}, ${c.year}, $clock"
            }
        }
    }

    /** Seconds to add to UTC to get local time at a timestamp in [zone]. */
    fun systemOffsetOf(zone: ZoneId = ZoneId.systemDefault()): (Long) -> Long =
        { ts -> zone.rules.getOffset(Instant.ofEpochMilli(ts)).totalSeconds.toLong() }
}
