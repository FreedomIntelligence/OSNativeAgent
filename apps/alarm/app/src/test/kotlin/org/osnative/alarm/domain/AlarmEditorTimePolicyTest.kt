package org.osnative.alarm.domain

import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Test

class AlarmEditorTimePolicyTest {
    private val zone = ZoneId.of("Asia/Shanghai")

    @Test
    fun convertsMidnightNoonAndEveningToThreeWheelValues() {
        assertEquals(AlarmTimeSelection(AlarmEditorTimePolicy.AM, 12, 5), AlarmEditorTimePolicy.from24Hour(0, 5))
        assertEquals(AlarmTimeSelection(AlarmEditorTimePolicy.PM, 12, 30), AlarmEditorTimePolicy.from24Hour(12, 30))
        assertEquals(AlarmTimeSelection(AlarmEditorTimePolicy.PM, 11, 59), AlarmEditorTimePolicy.from24Hour(23, 59))
        assertEquals(0, AlarmEditorTimePolicy.to24Hour(AlarmTimeSelection(AlarmEditorTimePolicy.AM, 12, 5)))
        assertEquals(12, AlarmEditorTimePolicy.to24Hour(AlarmTimeSelection(AlarmEditorTimePolicy.PM, 12, 5)))
        assertEquals(23, AlarmEditorTimePolicy.to24Hour(AlarmTimeSelection(AlarmEditorTimePolicy.PM, 11, 5)))
    }

    @Test
    fun timeOnlySelectionUsesTodayOrTomorrowWithoutA_calendarPicker() {
        val now = epoch(2026, 9, 1, 10, 30)

        assertEquals(
            epoch(2026, 9, 1, 11, 0),
            AlarmEditorTimePolicy.nextOccurrence(
                AlarmTimeSelection(AlarmEditorTimePolicy.AM, 11, 0),
                now,
                zone,
            ),
        )
        assertEquals(
            epoch(2026, 9, 2, 10, 0),
            AlarmEditorTimePolicy.nextOccurrence(
                AlarmTimeSelection(AlarmEditorTimePolicy.AM, 10, 0),
                now,
                zone,
            ),
        )
    }

    @Test
    fun unchangedFutureOneOffAlarmKeepsItsAgentProvidedDate() {
        val now = epoch(2026, 9, 1, 10, 30)
        val future = epoch(2026, 9, 8, 19, 45)
        val selection = AlarmTimeSelection(AlarmEditorTimePolicy.PM, 7, 45)

        assertEquals(
            future,
            AlarmEditorTimePolicy.resolveForSave(future, true, selection, now, zone),
        )
        assertEquals(
            epoch(2026, 9, 1, 20, 0),
            AlarmEditorTimePolicy.resolveForSave(
                future,
                true,
                AlarmTimeSelection(AlarmEditorTimePolicy.PM, 8, 0),
                now,
                zone,
            ),
        )
    }

    private fun epoch(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
        ZonedDateTime.of(year, month, day, hour, minute, 0, 0, zone).toInstant().toEpochMilli()
}
