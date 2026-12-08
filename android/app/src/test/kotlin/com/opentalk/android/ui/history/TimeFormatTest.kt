package com.opentalk.android.ui.history

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

class TimeFormatTest {
    private fun ms(y: Int, mo: Int, d: Int, h: Int, mi: Int): Long =
        LocalDateTime.of(y, mo, d, h, mi).toInstant(ZoneOffset.UTC).toEpochMilli()

    private val utc: (Long) -> Long = { 0L }
    private val now = ms(2026, 10, 9, 16, 0)

    @Test
    fun todayShowsOnlyTheClock() {
        assertEquals("14:05", TimeFormat.whenLabel(ms(2026, 10, 9, 14, 5), now, utc))
        assertEquals("00:00", TimeFormat.whenLabel(ms(2026, 10, 9, 0, 0), now, utc))
    }

    @Test
    fun yesterdayIsNamed() {
        assertEquals("Yesterday 14:05", TimeFormat.whenLabel(ms(2026, 10, 8, 14, 5), now, utc))
        assertEquals("Yesterday 23:59", TimeFormat.whenLabel(ms(2026, 10, 8, 23, 59), now, utc))
    }

    @Test
    fun olderThisYearShowsMonthAndDay() {
        assertEquals("Oct 2, 08:00", TimeFormat.whenLabel(ms(2026, 10, 2, 8, 0), now, utc))
        assertEquals("Jan 1, 00:30", TimeFormat.whenLabel(ms(2026, 1, 1, 0, 30), now, utc))
    }

    @Test
    fun earlierYearsAddTheYear() {
        assertEquals("Dec 31, 2025, 23:00", TimeFormat.whenLabel(ms(2025, 12, 31, 23, 0), now, utc))
    }

    @Test
    fun theOffsetMovesTheDayBoundary() {
        // 23:30 UTC on Oct 8 is 05:00 on Oct 9 in UTC+5:30: "today", not "yesterday".
        val plus530: (Long) -> Long = { 19_800L }
        assertEquals("05:00", TimeFormat.whenLabel(ms(2026, 10, 8, 23, 30), now, plus530))
        assertEquals("Yesterday 23:30", TimeFormat.whenLabel(ms(2026, 10, 8, 23, 30), now, utc))
        val minus8: (Long) -> Long = { -8 * 3600L }
        assertEquals("Yesterday 15:30", TimeFormat.whenLabel(ms(2026, 10, 8, 23, 30), now, minus8))
    }

    @Test
    fun fullHasMonthDayYearAndClock() {
        assertEquals("Oct 9, 2026, 14:05", TimeFormat.full(ms(2026, 10, 9, 14, 5), 0))
        assertEquals("Jan 1, 1970, 00:00", TimeFormat.full(0, 0))
    }

    @Test
    fun civilFromDaysAgreesWithJavaTimeAcrossTwoCenturies() {
        var day = LocalDate.of(1900, 1, 1).toEpochDay()
        val end = LocalDate.of(2100, 12, 31).toEpochDay()
        while (day <= end) {
            val expected = LocalDate.ofEpochDay(day)
            assertEquals(Triple(expected.year, expected.monthValue, expected.dayOfMonth), TimeFormat.civilFromDays(day))
            day += 17
        }
        assertEquals(Triple(2024, 2, 29), TimeFormat.civilFromDays(LocalDate.of(2024, 2, 29).toEpochDay()))
    }

    @Test
    fun negativeTimestampsFloorCorrectly() {
        // One second before the epoch is 23:59 on Dec 31, 1969.
        assertEquals("Dec 31, 1969, 23:59", TimeFormat.full(-1000, 0))
    }

    @Test
    fun systemOffsetUsesTheZoneRulesAtThatInstant() {
        val offsetOf = TimeFormat.systemOffsetOf(ZoneId.of("Europe/Berlin"))
        assertEquals(3600L, offsetOf(ms(2026, 1, 15, 12, 0)))
        assertEquals(7200L, offsetOf(ms(2026, 7, 15, 12, 0)))
    }

    @Test
    fun digitsStayAsciiUnderAnArabicLocale() {
        val saved = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.forLanguageTag("ar-EG"))
            assertEquals("14:05", TimeFormat.clock(ms(2026, 10, 9, 14, 5), 0))
            assertEquals("Oct 9, 2026, 07:08", TimeFormat.full(ms(2026, 10, 9, 7, 8), 0))
        } finally {
            java.util.Locale.setDefault(saved)
        }
    }
}
