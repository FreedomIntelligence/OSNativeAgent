package com.dynamicworld.hotelbooking

import com.dynamicworld.hotelbooking.database.entities.Booking
import com.dynamicworld.hotelbooking.domain.hotelCancellationTermsAtLogicalTime
import com.dynamicworld.hotelbooking.domain.logicalUtcDate
import java.time.Instant
import java.time.LocalDate
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HotelLogicalTimeTest {
    private val logicalNow = Instant.parse("2027-01-11T00:30:00Z").toEpochMilli()

    @Test
    fun utcBusinessDateDoesNotDependOnDeviceTimezone() {
        val original = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
            assertEquals(LocalDate.parse("2027-01-11"), logicalUtcDate(logicalNow))
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"))
            assertEquals(LocalDate.parse("2027-01-11"), logicalUtcDate(logicalNow))
        } finally {
            TimeZone.setDefault(original)
        }
    }

    @Test
    fun cancellationPolicyUsesLogicalUtcDate() {
        assertEquals(
            25_000L to 0L,
            hotelCancellationTermsAtLogicalTime(
                status = "confirmed",
                totalPrice = 250.0,
                checkInDate = "2027-01-12",
                logicalTimeMs = logicalNow,
            ),
        )
        assertEquals(
            0L to 25_000L,
            hotelCancellationTermsAtLogicalTime(
                status = "confirmed",
                totalPrice = 250.0,
                checkInDate = "2027-01-11",
                logicalTimeMs = logicalNow,
            ),
        )
    }

    @Test
    fun unpaidReservationDoesNotPromiseRefundOrCancellationCharge() {
        for (status in listOf("pending", "pending_payment", "failed")) {
            for (checkIn in listOf("2027-01-10", "2027-01-12")) {
                assertEquals("$status / $checkIn", 0L to 0L,
                    hotelCancellationTermsAtLogicalTime(status, 250.0, checkIn, logicalNow))
            }
        }
    }

    @Test
    fun bookingHistoryUsesLogicalWorldDate() {
        assertTrue(isBookingHistoryAtLogicalTime(booking("2027-01-10"), logicalNow))
        assertFalse(isBookingHistoryAtLogicalTime(booking("2027-01-11"), logicalNow))
        assertFalse(isBookingHistoryAtLogicalTime(booking("2027-01-12"), logicalNow))
        assertTrue(
            isBookingHistoryAtLogicalTime(
                booking("2027-01-12", status = "cancelled"),
                logicalNow,
            )
        )
    }

    private fun booking(checkOutDate: String, status: String = "confirmed") = Booking(
        booking_id = 1L,
        hotel_id = 1L,
        guest_name = "Guest",
        guest_phone = "10086",
        check_in_date = "2027-01-09",
        check_out_date = checkOutDate,
        num_guests = 1,
        num_rooms = 1,
        total_price = 250.0,
        status = status,
        order_handle = "booking_handle_1",
    )
}
