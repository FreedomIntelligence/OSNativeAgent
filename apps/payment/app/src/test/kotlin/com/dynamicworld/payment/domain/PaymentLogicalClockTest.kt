package com.dynamicworld.payment.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PaymentLogicalClockTest {
    @Test
    fun `expiry is evaluated against logical scenario time`() {
        val expiresAt = 1_799_651_100_000L

        assertFalse(PaymentLogicalClock.isExpired(expiresAt, 1_799_650_800_000L))
        assertTrue(PaymentLogicalClock.isExpired(expiresAt, expiresAt))
    }

    @Test
    fun `logical clock never falls back or moves backwards`() {
        assertFails("logical_world_time_unavailable") {
            PaymentLogicalClock.requireCurrent(null)
        }
        assertEquals(
            1_799_651_100_000L,
            PaymentLogicalClock.advance("1799650800000", 1_799_651_100_000L),
        )
        assertFails("scenario_time_cannot_move_backwards") {
            PaymentLogicalClock.advance("1799651100000", 1_799_650_800_000L)
        }
    }

    private fun assertFails(message: String, block: () -> Unit) {
        try {
            block()
            fail("Expected failure containing $message")
        } catch (error: RuntimeException) {
            assertTrue(error.message.orEmpty().contains(message))
        }
    }
}
