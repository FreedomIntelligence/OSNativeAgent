package com.dynamicworld.hotelbooking.domain

import com.dynamicworld.hotelbooking.database.entities.RoomNightInventory
import com.dynamicworld.hotelbooking.database.entities.RoomOffer
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.round

data class RoomStayProjection(
    val roomId: String,
    val checkInDate: String,
    val checkOutDate: String,
    val nights: Long,
    val averageNightlyRate: Double,
    val totalPerRoom: Double,
    val availableUnits: Int,
    val rows: List<RoomNightInventory>,
)

data class HotelStaySummary(
    val hotelId: Long,
    val checkInDate: String,
    val checkOutDate: String,
    val fromAverageNightlyRate: Double,
    val fromTotalPerRoom: Double,
    val availableUnits: Int,
)

internal fun summarizeHotelStay(
    hotelId: Long,
    projections: List<RoomStayProjection>,
): HotelStaySummary? {
    val available = projections.filter { it.availableUnits > 0 }
    val cheapest = (available.ifEmpty { projections })
        .minByOrNull(RoomStayProjection::totalPerRoom) ?: return null
    return HotelStaySummary(
        hotelId = hotelId,
        checkInDate = cheapest.checkInDate,
        checkOutDate = cheapest.checkOutDate,
        fromAverageNightlyRate = cheapest.averageNightlyRate,
        fromTotalPerRoom = cheapest.totalPerRoom,
        availableUnits = projections.sumOf(RoomStayProjection::availableUnits),
    )
}

/** Deterministic fictional-market policy used by RESET and lazy range expansion. */
internal fun defaultRoomNight(room: RoomOffer, date: LocalDate, now: Long): RoomNightInventory {
    val weekendMultiplier = when (date.dayOfWeek) {
        DayOfWeek.FRIDAY, DayOfWeek.SATURDAY -> 1.12
        DayOfWeek.SUNDAY -> 1.05
        else -> 1.0
    }
    // A stable event-demand pulse creates a second, inspectable variation
    // without consulting emulator wall time or a private remote service.
    // The 11th is the fixture's inspectable convention-demand date. Keep it
    // disjoint from the weekend rule so two independent causes do not silently
    // compound into a price neither the PRD nor tests can explain.
    val demandMultiplier = if (date.dayOfMonth == 11) 1.08 else 1.0
    val rate = round(room.price_per_night * weekendMultiplier * demandMultiplier * 100.0) / 100.0
    val demandHeld = if (date.dayOfWeek == DayOfWeek.SATURDAY && room.available_units > 2) 1 else 0
    return RoomNightInventory(
        room_id = room.room_id,
        stay_date = date.toString(),
        nightly_rate = rate,
        capacity_units = (room.available_units - demandHeld).coerceAtLeast(0),
        available_units = (room.available_units - demandHeld).coerceAtLeast(0),
        updated_at = now,
    )
}

internal fun projectRoomStay(
    room: RoomOffer,
    checkInDate: String,
    checkOutDate: String,
    rows: List<RoomNightInventory>,
): RoomStayProjection? {
    val checkIn = runCatching { LocalDate.parse(checkInDate) }.getOrNull() ?: return null
    val checkOut = runCatching { LocalDate.parse(checkOutDate) }.getOrNull() ?: return null
    val nights = ChronoUnit.DAYS.between(checkIn, checkOut).takeIf { it > 0L } ?: return null
    val expectedDates = (0 until nights).map { checkIn.plusDays(it).toString() }
    val indexed = rows.filter { it.room_id == room.room_id }.associateBy { it.stay_date }
    val exactRows = expectedDates.map { indexed[it] ?: return null }
    val total = exactRows.sumOf(RoomNightInventory::nightly_rate)
    return RoomStayProjection(
        roomId = room.room_id,
        checkInDate = checkInDate,
        checkOutDate = checkOutDate,
        nights = nights,
        averageNightlyRate = total / nights,
        totalPerRoom = total,
        availableUnits = exactRows.minOf(RoomNightInventory::available_units),
        rows = exactRows,
    )
}
