package com.dynamicworld.calendar.domain

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters
import java.util.Locale

/** One timezone for a calendar grid's dates, labels, positions and new slots.
 * Event storage remains absolute; event details retain their explicit timezone.
 */
class CalendarDisplayPolicy(val timeZoneId: String = CalendarEditorPolicy.defaultTimeZoneId()) {
    private val zone = ZoneId.of(timeZoneId)

    fun date(timestamp: Long): LocalDate = Instant.ofEpochMilli(timestamp).atZone(zone).toLocalDate()

    fun format(timestamp: Long, pattern: String): String =
        Instant.ofEpochMilli(timestamp).atZone(zone).format(DateTimeFormatter.ofPattern(pattern, Locale.US))

    fun clock(timestamp: Long): String = format(timestamp, "HH:mm")

    fun minutes(timestamp: Long): Int = Instant.ofEpochMilli(timestamp).atZone(zone).let {
        it.hour * 60 + it.minute
    }

    /** Convert wall-clock minutes, not elapsed minutes since midnight (DST). */
    fun atMinute(date: LocalDate, minute: Int = 0): Long {
        require(minute in 0..1440)
        return if (minute == 0 || minute == 1440) {
            date.plusDays(if (minute == 1440) 1 else 0).atStartOfDay(zone).toInstant().toEpochMilli()
        } else {
            date.atStartOfDay().plusMinutes(minute.toLong()).atZone(zone).toInstant().toEpochMilli()
        }
    }

    fun weekDays(now: Long, offset: Int, sundayFirst: Boolean): List<Long> {
        val first = if (sundayFirst) DayOfWeek.SUNDAY else DayOfWeek.MONDAY
        val start = date(now).with(TemporalAdjusters.previousOrSame(first)).plusWeeks(offset.toLong())
        return (0..6).map { atMinute(start.plusDays(it.toLong())) }
    }

    /** Bound a timed event to the visible civil day, including midnight ends. */
    fun rangeOnDay(start: Long, end: Long, day: LocalDate): IntRange? {
        val dayStart = atMinute(day)
        val dayEnd = atMinute(day.plusDays(1))
        if (end <= start || end <= dayStart || start >= dayEnd) return null
        val first = if (start <= dayStart) 0 else minutes(start)
        val last = if (end >= dayEnd) 1440 else minutes(end)
        return first..last
    }
}
