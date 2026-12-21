package com.dynamicworld.hotelbooking.domain

import com.dynamicworld.hotelbooking.database.entities.Hotel
import org.junit.Assert.*
import org.junit.Test

class HotelAlertPolicyTest {
    private val hotel = Hotel(9, "Harbor Hotel", "Bay City", 4.2, 260.0, "[]", 0, false)

    @Test fun priceDropAndReopeningDescribeObservableFacts() {
        val message = HotelAlertPolicy.summary(hotel, hotel.copy(
            price_per_night = 210.0, available_rooms = 3, is_available = true,
        ), true)!!
        assertTrue(message.contains("Harbor Hotel"))
        assertTrue(message.contains("dropped from USD 260.00 to USD 210.00 per night"))
        assertTrue(message.contains("available again"))
        assertTrue(message.contains("check your dates and room type"))
    }

    @Test fun anUnsubscribedHotelIsSilent() {
        assertNull(HotelAlertPolicy.summary(hotel, hotel.copy(price_per_night = 100.0), false))
    }

    @Test fun repeatsAndUnrelatedCatalogFieldsAreSilent() {
        assertNull(HotelAlertPolicy.summary(hotel, hotel.copy(), true))
        assertNull(HotelAlertPolicy.summary(hotel, hotel.copy(photo_key = "another_photo", rating = 4.7), true))
        assertNull(HotelAlertPolicy.summary(hotel, hotel.copy(hotel_id = 10, price_per_night = 100.0), true))
    }

    @Test fun inventoryChangesDoNotRequireAPriceDrop() {
        val available = hotel.copy(available_rooms = 3, is_available = true)
        assertTrue(HotelAlertPolicy.summary(hotel, available, true)!!.contains("available again"))
        assertTrue(HotelAlertPolicy.summary(available, hotel, true)!!.contains("currently unavailable"))
        assertTrue(HotelAlertPolicy.summary(available, available.copy(available_rooms = 2), true)!!.contains("availability has changed"))
    }

    @Test fun priceIncreasesAreUpdatesAndUnavailableStockDoesNotClaimReopening() {
        val message = HotelAlertPolicy.summary(hotel, hotel.copy(price_per_night = 300.0), true)!!
        assertTrue(message.contains("changed from USD 260.00 to USD 300.00"))
        assertFalse(message.contains("dropped"))
        assertFalse(message.contains("available again"))
        assertNull(HotelAlertPolicy.summary(hotel, hotel.copy(available_rooms = 5), true))
    }
}
