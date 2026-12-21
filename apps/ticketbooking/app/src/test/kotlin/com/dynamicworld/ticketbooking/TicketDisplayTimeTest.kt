package com.dynamicworld.ticketbooking

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.ZoneId

class TicketDisplayTimeTest {
    @Test
    fun `journey cards project absolute time into the phone timezone`() {
        assertEquals(
            "Jan 11, 2027 · 19:00",
            formatTimeForDisplay(1_799_665_200_000L, ZoneId.of("Asia/Shanghai")),
        )
    }
}
