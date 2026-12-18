package com.dynamicworld.calendar.domain

import com.dynamicworld.calendar.system.SystemCalendarSyncResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CalendarSystemReadbackPolicyTest {
    private val preliminary = CalendarOperationReceipt(
        operationId = "op_1",
        operationType = "create_event",
        eventId = "evt_1",
        status = "succeeded",
    )

    @Test
    fun successfulReadbackQualifiesReceipt() {
        val settled = CalendarSystemReadbackPolicy.settle(
            preliminary,
            SystemCalendarSyncResult(succeeded = true, eventCount = 1),
        )

        assertTrue(settled.systemReadbackVerified)
        assertEquals("", settled.systemSyncError)
        assertEquals("succeeded", settled.status)
    }

    @Test
    fun failedReadbackLeavesSuccessExplicitlyUnverified() {
        val settled = CalendarSystemReadbackPolicy.settle(
            preliminary,
            SystemCalendarSyncResult(
                succeeded = false,
                error = "calendar_readback_mismatch",
            ),
        )

        assertFalse(settled.systemReadbackVerified)
        assertEquals("calendar_readback_mismatch", settled.systemSyncError)
        assertEquals("succeeded", settled.status)
    }
}
