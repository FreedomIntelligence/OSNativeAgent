package com.dynamicworld.calendar.system

import com.dynamicworld.calendar.database.entities.Event
import java.time.*
import org.junit.Assert.*
import org.junit.Test

class SystemCalendarAllDayTest {
    @Test fun allDayMirrorUsesUtcCivilDatesAndDayDuration() {
        val zone = ZoneId.of("America/New_York")
        val first = LocalDate.parse("2026-03-08").atStartOfDay(zone)
        val event = Event(event_id = "probe", title = "Probe", is_all_day = true, time_zone = zone.id,
            start_time = first.toInstant().toEpochMilli(), end_time = first.plusDays(1).toInstant().toEpochMilli(),
            recurrence_rule = "FREQ=DAILY", created_at = 0, updated_at = 0)
        val projection = SystemCalendarProjection.from(event, "episode")
        assertTrue(projection.allDay)
        assertEquals("UTC", projection.timeZone)
        assertEquals("P1D", projection.duration)
        assertEquals(LocalDate.parse("2026-03-08").atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(), projection.startTime)
        assertEquals(86_400_000L, projection.endTime - projection.startTime)
        assertFalse(SystemCalendarReadbackVerifier.matches(listOf(projection), listOf(projection.copy(allDay = false))))
    }
}
