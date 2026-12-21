package com.dynamicworld.ticketbooking.domain

import com.dynamicworld.ticketbooking.database.entities.Trip

/** Public journey state, including terminals even while a delay is in effect. */
internal object TicketJourneyNotice {
    fun summary(trip: Trip, date: String): String {
        val status = when (trip.service_status) {
            TicketWorldPolicy.STATUS_CANCELLED ->
                "was cancelled${trip.status_reason.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ""}"
            TicketWorldPolicy.STATUS_BOARDING -> "is boarding"
            TicketWorldPolicy.STATUS_DEPARTED -> "has departed"
            TicketWorldPolicy.STATUS_ARRIVED -> "has arrived"
            else -> if (trip.delay_min > 0) "is delayed ${trip.delay_min} minutes" else "booking details updated"
        }
        val locations = buildList {
            trip.terminal.takeIf { it.isNotBlank() }?.let {
                add(if (trip.mode == "train") "Departure platform $it" else "Departure terminal $it")
            }
            trip.arrival_terminal.takeIf { it.isNotBlank() }?.let {
                add(if (trip.mode == "train") "Arrival platform $it" else "Arrival terminal $it")
            }
        }
        return (listOf("$date · ${trip.carrier} ${trip.trip_id} $status") + locations).joinToString(" · ")
    }
}
