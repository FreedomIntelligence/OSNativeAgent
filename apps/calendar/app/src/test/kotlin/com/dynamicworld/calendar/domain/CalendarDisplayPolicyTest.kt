package com.dynamicworld.calendar.domain

import java.time.Instant
import java.time.LocalDate
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CalendarDisplayPolicyTest {
    private val start = Instant.parse("2027-07-12T07:00:00Z").toEpochMilli()
    private val end = Instant.parse("2027-07-12T09:00:00Z").toEpochMilli()

    @Test
    fun `Shanghai event label and grid position match its editor time`() {
        val display = CalendarDisplayPolicy("Asia/Shanghai")
        assertEquals("15:00", display.clock(start))
        assertEquals("17:00", display.clock(end))
        assertEquals(900, display.minutes(start))
        assertEquals(900..1020, display.rangeOnDay(start, end, LocalDate.parse("2027-07-12")))
        assertEquals(CalendarEditorPolicy.timeInput(start, "Asia/Shanghai"), display.clock(start))
    }

    @Test
    fun `display timezone is explicit and does not mutate the event timestamp`() {
        assertEquals("07:00", CalendarDisplayPolicy("UTC").clock(start))
        assertEquals("00:00", CalendarDisplayPolicy("America/Los_Angeles").clock(start))
        val shanghai = CalendarDisplayPolicy("Asia/Shanghai")
        assertEquals(start, shanghai.atMinute(shanghai.date(start), 900))
    }

    @Test
    fun `device timezone is used when a view is opened`() {
        val previous = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"))
            assertEquals("15:00", CalendarDisplayPolicy().clock(start))
        } finally {
            TimeZone.setDefault(previous)
        }
    }

    @Test
    fun `local date and month grouping cross the UTC midnight boundary`() {
        val timestamp = Instant.parse("2027-06-30T17:30:00Z").toEpochMilli()
        val display = CalendarDisplayPolicy("Asia/Shanghai")
        assertEquals(LocalDate.parse("2027-07-01"), display.date(timestamp))
        assertEquals("July 2027", display.format(timestamp, "MMMM yyyy"))
        assertEquals("01:30", display.clock(timestamp))
    }

    @Test
    fun `week starts in the visible local date with either first weekday`() {
        val now = Instant.parse("2027-07-11T17:00:00Z").toEpochMilli()
        val display = CalendarDisplayPolicy("Asia/Shanghai")
        assertEquals(LocalDate.parse("2027-07-12"), display.date(display.weekDays(now, 0, false).first()))
        assertEquals(LocalDate.parse("2027-07-11"), display.date(display.weekDays(now, 0, true).first()))
        assertEquals(LocalDate.parse("2027-07-19"), display.date(display.weekDays(now, 1, false).first()))
    }

    @Test
    fun `new slot roundtrips at nine on both DST transition dates`() {
        val display = CalendarDisplayPolicy("America/Los_Angeles")
        val spring = display.atMinute(LocalDate.parse("2027-03-14"), 540)
        val fall = display.atMinute(LocalDate.parse("2027-11-07"), 540)
        assertEquals(Instant.parse("2027-03-14T16:00:00Z").toEpochMilli(), spring)
        assertEquals(Instant.parse("2027-11-07T17:00:00Z").toEpochMilli(), fall)
        assertEquals("09:00", display.clock(spring))
        assertEquals("09:00", display.clock(fall))
    }

    @Test
    fun `week uses civil midnights across a twenty-three-hour day`() {
        val display = CalendarDisplayPolicy("America/Los_Angeles")
        val days = display.weekDays(Instant.parse("2027-03-14T12:00:00Z").toEpochMilli(), 0, true)
        assertEquals(23 * 3_600_000L, days[1] - days[0])
        days.forEach { assertEquals("00:00", display.clock(it)) }
        assertEquals(LocalDate.parse("2027-03-20"), display.date(days.last()))
    }

    @Test
    fun `an event ending at midnight occupies the previous day until twenty-four`() {
        val display = CalendarDisplayPolicy("Asia/Shanghai")
        val start = Instant.parse("2027-07-12T15:00:00Z").toEpochMilli()
        val end = Instant.parse("2027-07-12T16:00:00Z").toEpochMilli()
        assertEquals(1380..1440, display.rangeOnDay(start, end, LocalDate.parse("2027-07-12")))
        assertNull(display.rangeOnDay(start, end, LocalDate.parse("2027-07-13")))
    }

    @Test
    fun `cross-day event is clipped to each displayed date`() {
        val display = CalendarDisplayPolicy("Asia/Shanghai")
        val start = Instant.parse("2027-07-12T15:00:00Z").toEpochMilli()
        val end = Instant.parse("2027-07-13T01:00:00Z").toEpochMilli()
        assertEquals(1380..1440, display.rangeOnDay(start, end, LocalDate.parse("2027-07-12")))
        assertEquals(0..540, display.rangeOnDay(start, end, LocalDate.parse("2027-07-13")))
    }
}
