package com.dynamicworld.hotelbooking.domain

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HotelQuoteLifetimeTest {
    @Test fun slowFormCompletionStillHasAValidQuote() {
        val issued = 1815207176007L
        val expiry = HotelQuoteLifetime.expiresAt(issued)
        // The observed failed run needed over seven minutes before submitting.
        assertFalse(HotelQuoteLifetime.isExpired(issued + 422045L, expiry))
        assertFalse(HotelQuoteLifetime.isExpired(issued + 15 * 60000L, expiry))
        assertTrue(HotelQuoteLifetime.isExpired(issued + 15 * 60000L + 1, expiry))
    }
}
