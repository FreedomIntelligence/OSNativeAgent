package com.dynamicworld.hotelbooking.domain

import com.dynamicworld.hotelbooking.database.entities.RoomOffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class RoomNightPolicyTest {
    private val room = RoomOffer(
        room_id = "room_1_standard",
        hotel_id = 1L,
        name = "City King Room",
        bed_config = "1 king bed",
        max_guests = 2,
        price_per_night = 100.0,
        available_units = 5,
        breakfast_included = false,
        cancellation_policy = "Free cancellation before check-in",
        amenity_summary = "Wi-Fi",
        photo_key = "standard",
        updated_at = 1L,
    )

    @Test
    fun weekendAndDemandDatesHaveDeterministicInspectibleRates() {
        val weekday = defaultRoomNight(room, LocalDate.parse("2027-08-09"), 1L)
        val demandWeekday = defaultRoomNight(room, LocalDate.parse("2027-08-11"), 1L)
        val saturday = defaultRoomNight(room, LocalDate.parse("2027-08-14"), 1L)

        assertEquals(100.0, weekday.nightly_rate, 0.0)
        assertEquals(108.0, demandWeekday.nightly_rate, 0.0)
        assertEquals(112.0, saturday.nightly_rate, 0.0)
        assertEquals(5, weekday.capacity_units)
        assertEquals(4, saturday.capacity_units)
        assertEquals(saturday.capacity_units, saturday.available_units)
    }

    @Test
    fun stayProjectionSumsExactNightsAndUsesBottleneckAvailability() {
        val first = defaultRoomNight(room, LocalDate.parse("2027-08-13"), 1L)
        val second = defaultRoomNight(room, LocalDate.parse("2027-08-14"), 1L)
            .copy(available_units = 2)
        val projection = projectRoomStay(
            room,
            "2027-08-13",
            "2027-08-15",
            listOf(first, second),
        )

        assertNotNull(projection)
        assertEquals(224.0, projection!!.totalPerRoom, 0.0)
        assertEquals(112.0, projection.averageNightlyRate, 0.0)
        assertEquals(2, projection.availableUnits)
        assertEquals(2L, projection.nights)
    }

    @Test
    fun hotelSummaryKeepsSoldOutDateTruthInsteadOfFallingBackToStaticHotelRate() {
        val soldOut = projectRoomStay(
            room,
            "2027-08-09",
            "2027-08-10",
            listOf(defaultRoomNight(room, LocalDate.parse("2027-08-09"), 1L).copy(available_units = 0)),
        )!!

        val summary = summarizeHotelStay(1L, listOf(soldOut))

        assertNotNull(summary)
        assertEquals(0, summary!!.availableUnits)
        assertEquals(100.0, summary.fromTotalPerRoom, 0.0)
        assertTrue(summary.checkInDate == "2027-08-09")
    }
}
