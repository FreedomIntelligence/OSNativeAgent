package com.dynamicworld.calendar

import com.dynamicworld.calendar.database.entities.CalendarOperationRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CalendarOperationClockTest {
    @Test
    fun `receipt observation uses device time without replacing scenario time`() {
        val before = System.currentTimeMillis()
        val record = CalendarOperationRecord("op", "cancel_event", "event", "fingerprint", "succeeded", timestamp = 1000)
        val after = System.currentTimeMillis()
        assertEquals(1000, record.timestamp)
        assertTrue(record.observed_at_ms in before..after)
    }

    @Test
    fun `migrated unknown observation stays unknown`() {
        val record = CalendarOperationRecord("old", "cancel_event", "event", "fingerprint", "succeeded",
            timestamp = 1000, observed_at_ms = 0)
        assertEquals(0, record.observed_at_ms)
    }
}
