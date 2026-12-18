package com.dynamicworld.calendar.domain

import com.dynamicworld.calendar.database.entities.Event
import org.junit.Assert.assertEquals
import org.junit.Test

class RecurrenceExpanderTest {
    private fun event(
        start: Long,
        end: Long,
        rule: String = "",
        excluded: String = "",
        zone: String = "UTC",
    ) = Event(
        event_id = "evt_test",
        title = "Test",
        start_time = start,
        end_time = end,
        recurrence_rule = rule,
        series_id = if (rule.isBlank()) "" else "evt_test",
        series_role = if (rule.isBlank()) "standalone" else "master",
        excluded_dates = excluded,
        time_zone = zone,
        created_at = 0L,
        updated_at = 0L,
    )

    @Test
    fun `standalone event expands to a single in-range instance`() {
        val single = event(1_000L, 1_500L)
        assertEquals(listOf(1_000L), RecurrenceExpander.expand(single, 0L, 2_000L))
        assertEquals(emptyList<Long>(), RecurrenceExpander.expand(single, 2_000L, 3_000L))
        // An instance overlapping the window start still counts.
        assertEquals(listOf(1_000L), RecurrenceExpander.expand(single, 500L, 1_200L))
    }

    @Test
    fun `daily rule expands with interval until the window ends`() {
        val daily = event(0L, 3_600_000L, rule = "FREQ=DAILY;INTERVAL=2")
        assertEquals(
            listOf(0L, 2 * DAY, 4 * DAY),
            RecurrenceExpander.expand(daily, 0L, 5 * DAY),
        )
    }

    @Test
    fun `count and until bound the generated occurrences`() {
        val counted = event(0L, 3_600_000L, rule = "FREQ=DAILY;COUNT=3")
        assertEquals(
            listOf(0L, DAY, 2 * DAY),
            RecurrenceExpander.expand(counted, 0L, 365 * DAY),
        )
        val until = event(0L, 3_600_000L, rule = "FREQ=DAILY;UNTIL=19700103T000000Z")
        assertEquals(
            listOf(0L, DAY, 2 * DAY),
            RecurrenceExpander.expand(until, 0L, 365 * DAY),
        )
    }

    @Test
    fun `excluded dates remove exactly matching instance starts`() {
        val daily = event(0L, 3_600_000L, rule = "FREQ=DAILY", excluded = "$DAY,${3 * DAY}")
        assertEquals(
            listOf(0L, 2 * DAY),
            RecurrenceExpander.expand(daily, 0L, 4 * DAY),
        )
        // A near miss does not exclude anything.
        val nearMiss = event(0L, 3_600_000L, rule = "FREQ=DAILY", excluded = "${DAY + 1}")
        assertEquals(
            listOf(0L, DAY, 2 * DAY),
            RecurrenceExpander.expand(nearMiss, 0L, 3 * DAY),
        )
    }

    @Test
    fun `exception instance starts replace master occurrences`() {
        val weekly = event(0L, 3_600_000L, rule = "FREQ=WEEKLY")
        assertEquals(
            listOf(0L, 14 * DAY),
            RecurrenceExpander.expand(weekly, 0L, 21 * DAY, replacedInstanceStarts = setOf(7 * DAY)),
        )
    }

    @Test
    fun `weekly byday expands each listed weekday per interval week`() {
        // 2026-08-26 is a Wednesday; anchor a MO,WE,FR weekly rule at 09:00 UTC.
        val startCal = java.util.GregorianCalendar(java.util.TimeZone.getTimeZone("UTC")).apply {
            set(2026, java.util.Calendar.AUGUST, 24, 9, 0, 0) // Monday
            set(java.util.Calendar.MILLISECOND, 0)
        }
        val start = startCal.timeInMillis
        val weekly = event(start, start + 3_600_000L, rule = "FREQ=WEEKLY;BYDAY=MO,WE,FR")
        assertEquals(
            listOf(start, start + 2 * DAY, start + 4 * DAY, start + 7 * DAY),
            RecurrenceExpander.expand(weekly, start, start + 8 * DAY),
        )
    }

    @Test
    fun `monthly rule keeps the day of month`() {
        val startCal = java.util.GregorianCalendar(java.util.TimeZone.getTimeZone("UTC")).apply {
            set(2026, java.util.Calendar.JANUARY, 15, 10, 0, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }
        val start = startCal.timeInMillis
        val feb = (startCal.clone() as java.util.GregorianCalendar).apply {
            add(java.util.Calendar.MONTH, 1)
        }.timeInMillis
        val mar = (startCal.clone() as java.util.GregorianCalendar).apply {
            add(java.util.Calendar.MONTH, 2)
        }.timeInMillis
        val monthly = event(start, start + 3_600_000L, rule = "FREQ=MONTHLY")
        assertEquals(
            listOf(start, feb, mar),
            RecurrenceExpander.expand(monthly, start, mar + 1),
        )
    }

    private companion object {
        const val DAY = 86_400_000L
    }

    @Test
    fun `old daily master does not exhaust the result budget before the query window`() {
        val daily = event(0L, 3_600_000L, rule = "FREQ=DAILY")
        assertEquals(listOf(2_000 * DAY, 2_001 * DAY),
            RecurrenceExpander.expand(daily, 2_000 * DAY, 2_002 * DAY))
        val counted = daily.copy(recurrence_rule = "FREQ=DAILY;COUNT=2001")
        assertEquals(listOf(2_000 * DAY), RecurrenceExpander.expand(counted, 2_000 * DAY, 2_002 * DAY))
    }

    @Test
    fun `weekly local clock remains nine on spring and autumn transitions`() {
        val zone = java.time.ZoneId.of("America/New_York")
        for (date in listOf("2026-03-01", "2026-10-25")) {
            val first = java.time.LocalDate.parse(date).atTime(9, 0).atZone(zone)
            val start = first.toInstant().toEpochMilli()
            val next = first.plusWeeks(1).toInstant().toEpochMilli()
            val rule = event(start, start + 3_600_000, "FREQ=WEEKLY;BYDAY=SU", zone = zone.id)
            assertEquals(listOf(start, next), RecurrenceExpander.expand(rule, start, next + 1))
        }
    }

    @Test
    fun `old byday master returns a future instance after a thousand weeks`() {
        val start = java.time.LocalDate.parse("2000-01-03").atTime(9, 0).toInstant(java.time.ZoneOffset.UTC).toEpochMilli()
        val later = start + 1_100L * 7 * DAY
        val weekly = event(start, start + 3_600_000, "FREQ=WEEKLY;BYDAY=MO")
        assertEquals(listOf(later), RecurrenceExpander.expand(weekly, later, later + DAY))
    }

    @Test
    fun `all day recurrence uses each occurrence civil day length`() {
        val zone = java.time.ZoneId.of("America/New_York")
        val first = java.time.LocalDate.parse("2026-03-08").atStartOfDay(zone)
        val autumn = java.time.LocalDate.parse("2026-11-01").atStartOfDay(zone)
        val daily = event(first.toInstant().toEpochMilli(), first.plusDays(1).toInstant().toEpochMilli(),
            "FREQ=DAILY", zone = zone.id).copy(is_all_day = true)
        val late = autumn.plusHours(24).toInstant().toEpochMilli()
        assertEquals(listOf(autumn.toInstant().toEpochMilli()), RecurrenceExpander.expand(daily, late, late + 1))
    }
}
