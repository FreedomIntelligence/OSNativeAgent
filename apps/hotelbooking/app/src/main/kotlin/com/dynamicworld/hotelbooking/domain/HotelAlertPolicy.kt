package com.dynamicworld.hotelbooking.domain

import com.dynamicworld.hotelbooking.database.entities.Hotel
import java.util.Locale

/** Notifications describe current product changes; dates and room quotes require a fresh check. */
object HotelAlertPolicy {
    fun summary(before: Hotel, after: Hotel, enabled: Boolean): String? {
        if (!enabled || before.hotel_id != after.hotel_id) return null
        val changes = mutableListOf<String>()
        if (before.price_per_night != after.price_per_night) {
            val direction = if (after.price_per_night < before.price_per_night) "dropped" else "changed"
            changes += "Listed price $direction from ${money(before.price_per_night)} to ${money(after.price_per_night)} per night."
        }
        val wasAvailable = before.is_available && before.available_rooms > 0
        val isAvailable = after.is_available && after.available_rooms > 0
        if (wasAvailable != isAvailable) {
            changes += if (isAvailable) "Rooms are listed as available again." else "Rooms are currently unavailable."
        } else if (isAvailable && before.available_rooms != after.available_rooms) {
            changes += "Listed room availability has changed."
        }
        if (changes.isEmpty()) return null
        return "${after.name}: ${changes.joinToString(" ")} Open the hotel to check your dates and room type."
    }

    private fun money(value: Double): String = String.format(Locale.US, "USD %.2f", value)
}
