package com.dynamicworld.calendar.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CalendarWorldPolicyTest {
    @Test
    fun `event advances from upcoming through in progress to completed`() {
        assertEquals("upcoming", CalendarWorldPolicy.temporalState("confirmed", 100L, 200L, 99L))
        assertEquals("in_progress", CalendarWorldPolicy.temporalState("confirmed", 100L, 200L, 100L))
        assertEquals("completed", CalendarWorldPolicy.temporalState("confirmed", 100L, 200L, 200L))
    }

    @Test
    fun `cancellation dominates clock state`() {
        assertEquals("cancelled", CalendarWorldPolicy.temporalState("cancelled", 100L, 200L, 150L))
        assertNull(CalendarWorldPolicy.nextTransitionAt("cancelled", 100L, 200L, 0L))
    }

    @Test
    fun `start and end transitions have ordinary lifecycle notifications`() {
        assertEquals(
            CalendarTemporalNotification("event_started", "Starting now: Team call"),
            CalendarWorldPolicy.temporalNotification("in_progress", "Team call"),
        )
        assertEquals(
            CalendarTemporalNotification("event_ended", "Ended: Team call"),
            CalendarWorldPolicy.temporalNotification("completed", "Team call"),
        )
        assertNull(CalendarWorldPolicy.temporalNotification("upcoming", "Team call"))
        assertNull(CalendarWorldPolicy.temporalNotification("cancelled", "Team call"))
    }
}
