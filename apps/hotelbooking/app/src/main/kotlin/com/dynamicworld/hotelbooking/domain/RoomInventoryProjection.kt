package com.dynamicworld.hotelbooking.domain

import com.dynamicworld.hotelbooking.database.entities.RoomOffer

/**
 * Projects a property-level inventory event into room SKUs without inventing
 * or losing units. The exact sum is a research-world invariant and is kept in
 * a pure function so JVM regressions catch drift before device replay.
 */
internal fun projectRoomInventory(
    rooms: List<RoomOffer>,
    availableRooms: Int,
): Map<String, Int> {
    if (rooms.isEmpty()) return emptyMap()
    if (availableRooms <= 0) return rooms.associate { it.room_id to 0 }
    val currentTotal = rooms.sumOf { it.available_units.coerceAtLeast(0) }
    if (currentTotal <= 0) {
        return rooms.mapIndexed { index, room ->
            room.room_id to if (index == 0) availableRooms else 0
        }.toMap()
    }
    val result = rooms.associate { room ->
        room.room_id to
            ((availableRooms.toLong() * room.available_units.coerceAtLeast(0)) / currentTotal).toInt()
    }.toMutableMap()
    var remainder = availableRooms - result.values.sum()
    rooms.sortedWith(compareByDescending<RoomOffer> { it.available_units }.thenBy { it.room_id })
        .forEach { room ->
            if (remainder > 0) {
                result[room.room_id] = result.getValue(room.room_id) + 1
                remainder -= 1
            }
        }
    return result
}

/** Preserves the SKU's explicit price differential during a market update. */
internal fun projectRoomPrice(
    roomPrice: Double,
    previousHotelPrice: Double,
    newHotelPrice: Double,
): Double = (newHotelPrice + (roomPrice - previousHotelPrice)).coerceAtLeast(0.0)
