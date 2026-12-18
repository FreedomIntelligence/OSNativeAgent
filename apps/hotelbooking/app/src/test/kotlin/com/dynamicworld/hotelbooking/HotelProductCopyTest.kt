package com.dynamicworld.hotelbooking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class HotelProductCopyTest {
    @Test
    fun internalBookingHandleBecomesStablePublicConfirmation() {
        val confirmation = bookingConfirmationNumber("booking_handle_chengdu_expo", 31)

        assertEquals(confirmation, bookingConfirmationNumber("booking_handle_chengdu_expo", 31))
        assertFalse(confirmation.contains("booking", ignoreCase = true))
        assertFalse(confirmation.contains("chengdu", ignoreCase = true))
        assertEquals(11, confirmation.length)
    }

    @Test
    fun machineDatesBecomeGuestFacingDates() {
        assertEquals("Apr 4, 2027", formatStayDate("2027-04-04"))
        assertEquals("not-a-date", formatStayDate("not-a-date"))
    }

    @Test
    fun logicalTimestampIsReadableAndDeterministic() {
        assertEquals("Mar 28, 2027 · 8:00 AM UTC", formatStayTimestamp(1_806_220_800_000L))
    }
}
