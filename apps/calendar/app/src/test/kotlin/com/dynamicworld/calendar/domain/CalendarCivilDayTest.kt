package com.dynamicworld.calendar.domain

import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Test

class CalendarCivilDayTest {
    @Test fun `day end follows the next local midnight through DST`() {
        val zone = ZoneId.of("America/New_York")
        for ((date, hours) in listOf("2026-03-08" to 23L, "2026-11-01" to 25L)) {
            val start = LocalDate.parse(date).atStartOfDay(zone).toInstant().toEpochMilli()
            assertEquals(hours * 3_600_000, CalendarEditorPolicy.dayEnd(start, zone.id) - start)
            assertEquals(start, CalendarEditorPolicy.dayStart(start + 12 * 3_600_000, zone.id))
        }
    }
}
