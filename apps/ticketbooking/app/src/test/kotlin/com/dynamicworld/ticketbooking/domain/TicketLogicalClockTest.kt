package com.dynamicworld.ticketbooking.domain

import org.junit.Assert.assertEquals
import org.junit.Test

class TicketLogicalClockTest {
    @Test
    fun `scenario time wins over an earlier wall clock`() {
        assertEquals(
            1_799_656_200_001L,
            TicketLogicalClock.next(
                operationClock = "1799656200000",
                logicalTime = "1799656200000",
                lastSync = "1799656200000",
                fallbackLogicalMs = 1_785_000_000_000L,
            ),
        )
    }

    @Test
    fun `operation timestamps remain monotonic within one logical instant`() {
        assertEquals(
            1_799_656_200_004L,
            TicketLogicalClock.next(
                operationClock = "1799656200003",
                logicalTime = "1799656200000",
                lastSync = "1799656200000",
                fallbackLogicalMs = 1L,
            ),
        )
    }

    @Test
    fun `an empty operation clock starts from the supplied logical clock`() {
        assertEquals(
            1_799_650_800_000L,
            TicketLogicalClock.next(
                operationClock = null,
                logicalTime = null,
                lastSync = null,
                fallbackLogicalMs = 1_799_650_800_000L,
            ),
        )
    }

    @Test
    fun `world time advances but never regresses the operation clock`() {
        assertEquals(
            1_799_656_200_100L,
            TicketLogicalClock.advance("1799656200004", 1_799_656_200_100L),
        )
        assertEquals(
            1_799_656_200_200L,
            TicketLogicalClock.advance("1799656200200", 1_799_656_200_100L),
        )
    }
}
