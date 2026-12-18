package com.dynamicworld.hotelbooking.ui

import com.dynamicworld.hotelbooking.domain.matchesKeywordSearch

import com.dynamicworld.hotelbooking.database.entities.Hotel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect

private val AVAILABLE_HOTEL_ORDER =
    compareByDescending<Hotel> { it.rating }.thenBy { it.hotel_id }

internal fun projectHotelInventory(
    state: HotelBookingUiState,
    inventory: List<Hotel>,
): HotelBookingUiState {
    val availableHotels = inventory
        .filter(Hotel::is_available)
        .sortedWith(AVAILABLE_HOTEL_ORDER)
    val selectedHotelId = state.selectedHotel?.hotel_id
    return state.copy(
        hotels = filterHotels(availableHotels, state.locationFilter),
        // Search only presents currently bookable inventory, while historical
        // reservations must retain their hotel identity after a sell-out or
        // external cancellation.
        hotelDirectory = inventory.sortedBy(Hotel::hotel_id),
        selectedHotel = selectedHotelId?.let { selectedId ->
            inventory.firstOrNull { it.hotel_id == selectedId }
        },
    )
}

internal fun applyHotelLocationFilter(
    state: HotelBookingUiState,
    location: String,
): HotelBookingUiState = state.copy(
    hotels = filterHotels(state.hotelDirectory, location),
    locationFilter = location,
)

internal suspend fun collectHotelInventoryUpdates(
    inventory: Flow<List<Hotel>>,
    onInventory: (List<Hotel>) -> Unit,
) {
    inventory.collect(onInventory)
}

private fun filterHotels(hotels: List<Hotel>, location: String): List<Hotel> =
    hotels.filter { hotel ->
        hotel.is_available && (
            hotel.matchesKeywordSearch(location)
        )
    }.sortedWith(AVAILABLE_HOTEL_ORDER)
