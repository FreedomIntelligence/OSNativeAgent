package com.dynamicworld.ticketbooking.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TicketWorldPolicyTest {
    private val depart = 1_000_000L
    private val arrive = depart + 120L * 60_000L

    @Test
    fun `booking closes at effective departure and on carrier cancellation or insufficient capacity`() {
        assertTrue(TicketWorldPolicy.canBook("boarding", depart, 15, 2, 2, depart))
        assertFalse(TicketWorldPolicy.canBook("boarding", depart, 15, 2, 2, depart + 15 * 60_000L))
        assertFalse(TicketWorldPolicy.canBook("scheduled", depart, 0, 1, 2, depart - 1))
        for (status in listOf("cancelled", "departed", "arrived")) {
            assertFalse(TicketWorldPolicy.canBook(status, depart, 0, 2, 1, depart - 1))
        }
        assertTrue(TicketWorldPolicy.canBook("scheduled", depart, 0, 2, 1, depart - 1))
    }

    @Test
    fun `time advances scheduled journey through boarding departure and arrival`() {
        assertEquals(
            TicketWorldPolicy.STATUS_SCHEDULED,
            TicketWorldPolicy.statusAt("scheduled", depart, arrive, 0, depart - 31L * 60_000L),
        )
        assertEquals(
            TicketWorldPolicy.STATUS_BOARDING,
            TicketWorldPolicy.statusAt("scheduled", depart, arrive, 0, depart - 30L * 60_000L),
        )
        assertEquals(
            TicketWorldPolicy.STATUS_DEPARTED,
            TicketWorldPolicy.statusAt("boarding", depart, arrive, 0, depart),
        )
        assertEquals(
            TicketWorldPolicy.STATUS_ARRIVED,
            TicketWorldPolicy.statusAt("departed", depart, arrive, 0, arrive),
        )
    }

    @Test
    fun `delay shifts every time boundary`() {
        val delayedDepart = depart + 45L * 60_000L
        assertEquals(
            TicketWorldPolicy.STATUS_SCHEDULED,
            TicketWorldPolicy.statusAt("scheduled", depart, arrive, 45, depart),
        )
        assertEquals(
            TicketWorldPolicy.STATUS_DEPARTED,
            TicketWorldPolicy.statusAt("boarding", depart, arrive, 45, delayedDepart),
        )
    }

    @Test
    fun `cancelled and arrived journeys are terminal under clock reconciliation`() {
        assertEquals("cancelled", TicketWorldPolicy.statusAt("cancelled", depart, arrive, 0, arrive + 1))
        assertEquals("arrived", TicketWorldPolicy.statusAt("arrived", depart, arrive, 0, depart - 1))
        assertNull(TicketWorldPolicy.nextTransitionAt("cancelled", depart, arrive, 0, 0))
    }

    @Test
    fun `out of order carrier events cannot rewind completed travel`() {
        assertFalse(TicketWorldPolicy.canTransition("arrived", "departed"))
        assertFalse(TicketWorldPolicy.canTransition("departed", "boarding"))
        assertTrue(TicketWorldPolicy.canTransition("departed", "cancelled"))
        assertTrue(TicketWorldPolicy.canTransition("cancelled", "scheduled"))
    }

    @Test
    fun `service state maps to a separate order journey state`() {
        assertEquals("upcoming", TicketWorldPolicy.journeyStatus("scheduled"))
        assertEquals("in_progress", TicketWorldPolicy.journeyStatus("boarding"))
        assertEquals("completed", TicketWorldPolicy.journeyStatus("arrived"))
        assertEquals("disrupted", TicketWorldPolicy.journeyStatus("cancelled"))
    }
}
