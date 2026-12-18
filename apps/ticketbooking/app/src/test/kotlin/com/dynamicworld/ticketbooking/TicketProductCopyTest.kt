package com.dynamicworld.ticketbooking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class TicketProductCopyTest {
    @Test
    fun machineOrderHandleIsShownAsStableTravelConfirmation() {
        val confirmation = ticketConfirmationNumber("ticket_order_2201", "ticket_order_2201")
        assertEquals(confirmation, ticketConfirmationNumber("ticket_order_2201", "ticket_order_2201"))
        assertFalse(confirmation.contains("ticket_order"))
        assertEquals(11, confirmation.length)
    }
}
