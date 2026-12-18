package com.dynamicworld.ticketbooking.domain

import org.junit.Assert.*
import org.junit.Test

class TravelDocumentPolicyTest {
    @Test fun `national ID requires the full number with a valid birthday and checksum`() {
        assertTrue(TravelDocumentPolicy.valid("national_id", "11010519491231002X"))
        assertTrue(TravelDocumentPolicy.valid("national_id", "11010519491231002x"))
        assertFalse(TravelDocumentPolicy.valid("national_id", "002X"))
        assertFalse(TravelDocumentPolicy.valid("national_id", "110105194912310020"))
        assertFalse(TravelDocumentPolicy.valid("national_id", "11010519900230002X"))
        assertFalse(TravelDocumentPolicy.valid("national_id", "11010519491231002X123"))
    }

    @Test fun `passport rejects suffix-only values and accepts complete international formats`() {
        assertFalse(TravelDocumentPolicy.valid("passport", "A123"))
        assertTrue(TravelDocumentPolicy.valid("passport", "E1234A123"))
        assertTrue(TravelDocumentPolicy.valid("passport", "AB1234567"))
        assertFalse(TravelDocumentPolicy.valid("passport", "AB-1234567"))
        assertFalse(TravelDocumentPolicy.valid("other", "AB1234567"))
    }

    @Test fun `normalization retains the full value while summaries expose only a suffix`() {
        assertEquals("E1234A123", TravelDocumentPolicy.normalize(" e1234 a123 "))
        assertEquals("A123", TravelDocumentPolicy.last4("E1234A123"))
        assertEquals("•••• A123", TravelDocumentPolicy.masked("E1234A123"))
        assertEquals("•••• A123", TravelDocumentPolicy.masked("", "A123"))
        assertEquals("", TravelDocumentPolicy.masked(""))
    }
}
