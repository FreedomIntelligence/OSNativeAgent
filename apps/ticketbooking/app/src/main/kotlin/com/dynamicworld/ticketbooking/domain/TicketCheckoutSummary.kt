package com.dynamicworld.ticketbooking.domain

import com.dynamicworld.paymentprotocol.CheckoutSummary
import com.dynamicworld.ticketbooking.database.entities.TicketOrder
import com.dynamicworld.ticketbooking.database.entities.Trip
import java.time.ZoneId

/** Use only the inventory/selection being committed, never a later live Trip. */
fun ticketCheckoutSummary(
    order: TicketOrder,
    trip: Trip,
    travelers: List<TicketTravelerSpec>,
    quote: FlightBookingQuote?,
    zone: ZoneId,
): String = CheckoutSummary.lines(
    "${if (order.mode == "flight") "Flight" else "Train"} ${order.trip_id} · ${order.carrier}",
    "${order.origin} → ${order.destination} · ${if (trip.stops == 0) "Direct" else "${trip.stops} stop(s)"}",
    "Itinerary at booking ($zone):",
    "Depart: ${CheckoutSummary.time(TicketWorldPolicy.effectiveDepartAt(trip.depart_ts, trip.delay_min), zone)}",
    "Arrive: ${CheckoutSummary.time(TicketWorldPolicy.effectiveArriveAt(trip.arrive_ts, trip.delay_min), zone)}",
    "${order.cabin_class} · ${order.fare_brand_snapshot} · ${order.traveler_count} traveler(s)",
    travelers.mapIndexed { index, traveler ->
        val bag = quote?.baggage?.getOrNull(index)
        val baggage = if (quote == null || bag == null) traveler.baggageSelection else
            "${quote.fare.cabinKg} kg cabin bag; ${bag.checkedKg} kg checked baggage"
        "Traveler ${index + 1}: seat ${traveler.seatPreference}; $baggage"
    }.joinToString("\n"),
    "Insurance: ${quote?.insurance?.title ?: "None"}",
    "Total: ${CheckoutSummary.usd(order.price)}",
)
