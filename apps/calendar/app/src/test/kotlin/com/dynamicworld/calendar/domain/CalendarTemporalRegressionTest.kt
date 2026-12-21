package com.dynamicworld.calendar.domain

import com.dynamicworld.calendar.database.entities.Event
import java.time.*
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test

class CalendarTemporalRegressionTest {
    private fun event(start: Long, end: Long, rule: String, zone: String = "UTC") = Event(
        event_id = "probe", title = "Probe", start_time = start, end_time = end,
        recurrence_rule = rule, time_zone = zone, created_at = 0, updated_at = 0)
    private fun utc(date: String) = LocalDate.parse(date).atTime(10, 0).toInstant(ZoneOffset.UTC).toEpochMilli()

    @Test fun allDayMetadataEditAndDatePickerRoundTripKeepExclusiveEnd() {
        val zone = ZoneId.of("America/New_York")
        for (date in listOf("2026-03-08", "2026-11-01")) {
            val first = LocalDate.parse(date).atStartOfDay(zone).toInstant().toEpochMilli()
            val end = CalendarEditorPolicy.dayEnd(first, zone.id)
            assertEquals(end, CalendarEditorPolicy.allDayExclusiveEnd(first, end, zone.id))
            assertEquals(end, CalendarEditorPolicy.v1AllDayEnd(null, end, zone.id))
            assertEquals(end, CalendarEditorPolicy.v1AllDayEnd(first, 0, zone.id))
            assertEquals(first, CalendarEditorPolicy.allDayLastDate(end, zone.id))
            assertEquals(end, CalendarEditorPolicy.dayEnd(CalendarEditorPolicy.allDayLastDate(end, zone.id), zone.id))
        }
    }
    @Test fun invalidMonthAndLeapDatesDoNotMoveTheAnchorOrConsumeCount() {
        val january = utc("2026-01-31")
        assertEquals(listOf(january, utc("2026-03-31"), utc("2026-05-31")),
            RecurrenceExpander.expand(event(january, january + 3_600_000, "FREQ=MONTHLY;COUNT=3"), january, utc("2026-07-01")))
        val leap = utc("2024-02-29")
        assertEquals(listOf(leap, utc("2028-02-29")),
            RecurrenceExpander.expand(event(leap, leap + 3_600_000, "FREQ=YEARLY;COUNT=2"), leap, utc("2030-01-01")))
    }
    @Test fun nonexistentDailyTimeIsSkippedAndSubsequentTimesNeverDrift() {
        val zone = ZoneId.of("America/New_York")
        fun time(date: String) = LocalDate.parse(date).atTime(2, 30).atZone(zone).toInstant().toEpochMilli()
        val first = time("2026-03-07")
        val daily = event(first, first + 30 * 60_000, "FREQ=DAILY;COUNT=3", zone.id)
        assertEquals(listOf(first, time("2026-03-09"), time("2026-03-10")), RecurrenceExpander.expand(daily, first, time("2026-03-12")))
        val unbounded = daily.copy(recurrence_rule = "FREQ=DAILY")
        val wide = RecurrenceExpander.expand(unbounded, first, time("2026-03-15"))
        val lower = time("2026-03-10")
        assertEquals(wide.filter { it >= lower }, RecurrenceExpander.expand(unbounded, lower, time("2026-03-15")))
    }
    @Test fun weeklyWeekStartDoesNotDependOnLocale() {
        fun time(date: String) = LocalDate.parse(date).atTime(9, 0).toInstant(ZoneOffset.UTC).toEpochMilli()
        val original = Locale.getDefault()
        try {
            val first = time("2026-01-04")
            val weekly = event(first, first + 3_600_000, "FREQ=WEEKLY;INTERVAL=2;BYDAY=MO")
            for (locale in listOf(Locale.US, Locale.FRANCE)) {
                Locale.setDefault(locale)
                assertEquals(listOf(time("2026-01-12"), time("2026-01-26")), RecurrenceExpander.expand(weekly, first, time("2026-02-01")))
            }
        } finally { Locale.setDefault(original) }
    }
    @Test fun allDayInstanceEndsAtItsOwnNextMidnight() {
        val zone = ZoneId.of("America/New_York")
        val first = LocalDate.parse("2026-03-08").atStartOfDay(zone)
        val autumn = LocalDate.parse("2026-11-01").atStartOfDay(zone)
        val master = event(first.toInstant().toEpochMilli(), first.plusDays(1).toInstant().toEpochMilli(), "FREQ=DAILY", zone.id).copy(is_all_day = true)
        assertEquals(autumn.plusDays(1).toInstant().toEpochMilli(), RecurrenceExpander.instanceEnd(master, autumn.toInstant().toEpochMilli()))
    }
}
