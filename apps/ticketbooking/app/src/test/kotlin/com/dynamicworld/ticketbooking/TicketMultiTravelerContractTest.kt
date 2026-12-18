package com.dynamicworld.ticketbooking

import com.dynamicworld.ticketbooking.database.entities.TicketOrder
import org.junit.Assert.assertEquals
import org.junit.Test

class TicketMultiTravelerContractTest {
    @Test
    fun `order total and unit fare remain distinct for multiple travelers`() {
        val order = TicketOrder(
            order_id = "order_two",
            trip_id = "HA201",
            mode = "flight",
            carrier = "Eastwind Air",
            origin = "Shanghai",
            destination = "Beijing",
            depart_ts = 1_805_529_600_000L,
            cabin_class = "economy",
            price = 336.0,
            unit_price = 168.0,
            traveler_count = 2,
            passenger = "Lin Chen, Alex Morgan",
            created_at = 1_805_493_600_000L,
            updated_at = 1_805_493_600_000L,
        )

        assertEquals(2, order.traveler_count)
        assertEquals(168.0, order.unit_price, 0.0)
        assertEquals(336.0, order.price, 0.0)
    }
}
