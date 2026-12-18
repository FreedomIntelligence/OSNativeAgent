package com.dynamicworld.calendar.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CalendarEditorPolicyTest {
    @Test
    fun `moving a start preserves the existing duration`() {
        assertEquals(
            500L to 800L,
            CalendarEditorPolicy.moveStartPreservingDuration(100L, 400L, 500L),
        )
    }

    @Test
    fun `strict parser rejects impossible dates and times`() {
        assertNull(CalendarEditorPolicy.parse("2027-02-31", "15:00", "Asia/Shanghai"))
        assertNull(CalendarEditorPolicy.parse("2027-02-24", "25:00", "Asia/Shanghai"))
        assertEquals(
            1_803_453_000_000L,
            CalendarEditorPolicy.parse("2027-02-24", "15:10", "Asia/Shanghai"),
        )
    }

    @Test
    fun `new events start on the next half hour`() {
        assertEquals(1_800_000L, CalendarEditorPolicy.defaultStart(1L))
        assertEquals(3_600_000L, CalendarEditorPolicy.defaultStart(3_600_000L))
    }

    @Test
    fun `public list and detail timestamps use the explicit event timezone`() {
        val timestamp = 1_799_665_200_000L

        assertEquals(
            "Monday, January 11, 2027",
            CalendarEditorPolicy.dateSection(timestamp, "Asia/Shanghai"),
        )
        assertEquals(
            "Mon, Jan 11, 2027 · 19:00 GMT+08:00",
            CalendarEditorPolicy.dateTime(timestamp, "Asia/Shanghai"),
        )
    }

    @Test
    fun `native picker selections preserve civil date and time in event timezone`() {
        val original = requireNotNull(
            CalendarEditorPolicy.parse("2027-01-11", "19:50", "Asia/Shanghai"),
        )
        val nextDateSelection = requireNotNull(
            CalendarEditorPolicy.parse("2027-01-12", "00:00", "UTC"),
        )
        val movedDate = CalendarEditorPolicy.replaceDate(
            original,
            nextDateSelection,
            "Asia/Shanghai",
        )
        val movedTime = requireNotNull(
            CalendarEditorPolicy.replaceTime(movedDate, 23, 35, "Asia/Shanghai"),
        )

        assertEquals("2027-01-12", CalendarEditorPolicy.dateInput(movedTime, "Asia/Shanghai"))
        assertEquals("23:35", CalendarEditorPolicy.timeInput(movedTime, "Asia/Shanghai"))
        assertEquals(
            nextDateSelection,
            CalendarEditorPolicy.datePickerSelection(movedTime, "Asia/Shanghai"),
        )
        val end = requireNotNull(
            CalendarEditorPolicy.replaceTime(movedTime, 0, 5, "Asia/Shanghai"),
        ) + 86_400_000L
        assertEquals(
            "Tue, Jan 12 · 23:35–Wed, Jan 13 · 00:05 GMT+08:00",
            CalendarEditorPolicy.timeRange(movedTime, end, "Asia/Shanghai"),
        )
    }
}
