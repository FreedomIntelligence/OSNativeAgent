package com.dynamicworld.hotelbooking.domain

import com.dynamicworld.hotelbooking.database.entities.RoomOffer
import org.junit.Assert.assertEquals
import org.junit.Test

class RoomInventoryProjectionTest {
    @Test
    fun projectionKeepsExactAggregateAcrossIncreaseDecreaseAndSellOut() {
        val rooms = listOf(room("standard", 5), room("deluxe", 2))

        assertEquals(mapOf("standard" to 5, "deluxe" to 2), projectRoomInventory(rooms, 7))
        assertEquals(6, projectRoomInventory(rooms, 6).values.sum())
        assertEquals(1, projectRoomInventory(rooms, 1).values.sum())
        assertEquals(mapOf("standard" to 0, "deluxe" to 0), projectRoomInventory(rooms, 0))
    }

    @Test
    fun exhaustedSkusUseStableFirstRoomWithoutInventingExtraUnits() {
        val rooms = listOf(room("standard", 0), room("deluxe", 0))

        assertEquals(mapOf("standard" to 3, "deluxe" to 0), projectRoomInventory(rooms, 3))
    }

    @Test
    fun marketPriceKeepsRoomDifferential() {
        assertEquals(180.0, projectRoomPrice(220.0, 220.0, 180.0), 0.0)
        assertEquals(234.0, projectRoomPrice(274.0, 220.0, 180.0), 0.0)
    }

    private fun room(id: String, units: Int) = RoomOffer(
        room_id = id,
        hotel_id = 1,
        name = id,
        bed_config = "bed",
        max_guests = 2,
        price_per_night = 100.0,
        available_units = units,
        breakfast_included = false,
        cancellation_policy = "policy",
        amenity_summary = "amenities",
        photo_key = id,
        updated_at = 1L,
    )
}
