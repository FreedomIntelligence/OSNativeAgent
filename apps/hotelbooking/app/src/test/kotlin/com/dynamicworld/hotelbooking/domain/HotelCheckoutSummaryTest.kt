package com.dynamicworld.hotelbooking.domain

import com.dynamicworld.hotelbooking.database.entities.Booking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HotelCheckoutSummaryTest {
    @Test
    fun reviewUsesPersistedStayAndOccupancyWithoutCopyingPrivateGuestData() {
        val booking = Booking(hotel_id = 1L, guest_name = "Private Person", guest_phone = "private-phone",
            check_in_date = "2027-07-12", check_out_date = "2027-07-14", num_guests = 2, num_rooms = 1,
            room_name = "Twin room", room_bed_config = "2 single beds", total_price = 190.4, status = "pending_payment")
        val summary = hotelCheckoutSummary(booking, "Beijing, Guomao")
        listOf("Beijing, Guomao", "2027-07-12", "2027-07-14", "1 room(s)", "2 guest(s)", "Twin room", "2 single beds")
            .forEach { assertTrue(summary.contains(it)) }
        assertFalse(summary.contains("Private Person"))
        assertFalse(summary.contains("private-phone"))
    }
}
