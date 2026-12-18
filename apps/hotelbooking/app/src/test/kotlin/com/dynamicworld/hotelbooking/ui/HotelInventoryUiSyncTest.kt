package com.dynamicworld.hotelbooking.ui

import com.dynamicworld.hotelbooking.database.entities.Hotel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class HotelInventoryUiSyncTest {
    @Test
    fun advertisedHotelNameSearchMatchesWithoutInventingAvailability() {
        val available = hotel(id = 1, location = "Denver", price = 190.0).copy(name = "Airport Garden Hotel")
        val unavailable = hotel(id = 2, location = "Denver", price = 150.0).copy(name = "Airport Garden Annex", is_available = false)
        val initial = projectHotelInventory(HotelBookingUiState(), listOf(available, unavailable))
        for (query in listOf(" airport garden ", "AIRPORT GARDEN HOTEL", "Denver")) {
            assertEquals(listOf(1L), applyHotelLocationFilter(initial, query).hotels.map(Hotel::hotel_id))
        }
        assertTrue(applyHotelLocationFilter(initial, "Missing Hotel").hotels.isEmpty())
        val filtered = applyHotelLocationFilter(initial, "Airport Garden")
        assertTrue(projectHotelInventory(filtered, listOf(available.copy(is_available = false))).hotels.isEmpty())
    }

    @Test
    fun changingOrClearingSearchNeverReintroducesUnavailableHotels() {
        val available = hotel(id = 1, location = "Denver", price = 190.0)
        val unavailable = hotel(id = 2, location = "Denver", price = 150.0)
            .copy(is_available = false)
        val initial = projectHotelInventory(HotelBookingUiState(), listOf(available, unavailable))
        for (query in listOf("Denver", "  Denver  ", "")) {
            val filtered = applyHotelLocationFilter(initial, query)
            assertEquals(listOf(1L), filtered.hotels.map(Hotel::hotel_id))
            assertEquals(2, filtered.hotelDirectory.size)
        }
    }

    @Test
    fun inventoryUpdateRefreshesFilteredListPriceAndAvailability() {
        val initial = HotelBookingUiState(locationFilter = "Denver")
        val denver = hotel(id = 1, location = "Denver", price = 210.0)
        val sanFrancisco = hotel(id = 2, location = "San Francisco", price = 180.0)

        val first = projectHotelInventory(initial, listOf(denver, sanFrancisco))
        val updatedDenver = denver.copy(price_per_night = 165.0, available_rooms = 2)
        val refreshed = projectHotelInventory(first, listOf(updatedDenver, sanFrancisco))

        assertEquals(listOf(1L), refreshed.hotels.map(Hotel::hotel_id))
        assertEquals(165.0, refreshed.hotels.single().price_per_night, 0.0)
        assertEquals(2, refreshed.hotels.single().available_rooms)
        assertEquals(listOf(1L, 2L), refreshed.hotelDirectory.map(Hotel::hotel_id).sorted())
    }

    @Test
    fun selectedHotelRefreshesEvenWhenWorldEventMakesItUnavailable() {
        val selected = hotel(id = 7, location = "Denver", price = 240.0)
        val initial = projectHotelInventory(
            HotelBookingUiState(selectedHotel = selected),
            listOf(selected),
        ).copy(selectedHotel = selected)
        val unavailable = selected.copy(
            price_per_night = 275.0,
            available_rooms = 0,
            is_available = false,
        )

        val refreshed = projectHotelInventory(initial, listOf(unavailable))

        assertTrue(refreshed.hotels.isEmpty())
        assertEquals(listOf(7L), refreshed.hotelDirectory.map(Hotel::hotel_id))
        assertEquals(7L, refreshed.selectedHotel?.hotel_id)
        assertEquals(275.0, refreshed.selectedHotel?.price_per_night ?: 0.0, 0.0)
        assertEquals(0, refreshed.selectedHotel?.available_rooms)
        assertFalse(refreshed.selectedHotel?.is_available ?: true)
    }

    @Test
    fun locationFilterIsReappliedWhenRoomFlowEmitsNewInventory() {
        val initial = HotelBookingUiState(locationFilter = "Denver")
        val first = projectHotelInventory(
            initial,
            listOf(hotel(id = 1, location = "San Francisco", price = 190.0)),
        )

        val refreshed = projectHotelInventory(
            first,
            listOf(
                hotel(id = 1, location = "San Francisco", price = 190.0),
                hotel(id = 2, location = "Downtown Denver", price = 205.0),
            ),
        )

        assertEquals(listOf(2L), refreshed.hotels.map(Hotel::hotel_id))
        assertEquals("Denver", refreshed.locationFilter)
    }

    @Test
    fun roomFlowUpdatesListAndSelectedDetailWithinVisibilitySla() = runBlocking {
        val selected = hotel(id = 9, location = "Denver", price = 225.0)
        val updated = selected.copy(
            price_per_night = 175.0,
            available_rooms = 1,
        )
        var state = HotelBookingUiState(selectedHotel = selected)

        withTimeout(2_000) {
            collectHotelInventoryUpdates(flowOf(listOf(selected), listOf(updated))) { inventory ->
                state = projectHotelInventory(state, inventory)
            }
        }

        assertEquals(175.0, state.hotels.single().price_per_night, 0.0)
        assertEquals(1, state.hotels.single().available_rooms)
        assertEquals(175.0, state.selectedHotel?.price_per_night ?: 0.0, 0.0)
        assertEquals(1, state.selectedHotel?.available_rooms)
    }

    private fun hotel(
        id: Long,
        location: String,
        price: Double,
    ): Hotel = Hotel(
        hotel_id = id,
        name = "Hotel $id",
        location = location,
        rating = 4.5,
        price_per_night = price,
        amenities = "[]",
        available_rooms = 5,
        is_available = true,
    )
}
