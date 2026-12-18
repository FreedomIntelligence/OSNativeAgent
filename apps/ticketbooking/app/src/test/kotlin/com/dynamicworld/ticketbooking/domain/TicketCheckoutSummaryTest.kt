package com.dynamicworld.ticketbooking.domain

import com.dynamicworld.ticketbooking.database.entities.TicketOrder
import com.dynamicworld.ticketbooking.database.entities.Trip
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class TicketCheckoutSummaryTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val trip = Trip(
        "HA102", "flight", "Eastwind Air", "Shanghai", "Beijing",
        Instant.parse("2027-03-01T11:00:00Z").toEpochMilli(),
        Instant.parse("2027-03-01T14:00:00Z").toEpochMilli(), 180, "economy", 176.0, last_updated_at = 1,
    )
    private fun order(quote: FlightBookingQuote) = TicketOrder(
        "order_1", trip.trip_id, trip.mode, trip.carrier, trip.origin, trip.destination,
        trip.depart_ts, trip.cabin_class, quote.totalMinor / 100.0,
        traveler_count = quote.travelerCount, fare_brand_snapshot = quote.fare.title,
        created_at = 1, updated_at = 1,
    )
    private fun traveler(bag: String, seat: String = "window") = TicketTravelerSpec(
        name = "Private Name", documentType = "passport", documentNumber = "E12341234", seatPreference = seat, baggageSelection = bag,
    )

    @Test fun `confirmation includes flight constraints and excludes identity documents`() {
        val q = FlightFarePolicy.quote(trip, "basic", listOf("included"), "none")
        val summary = ticketCheckoutSummary(order(q), trip, listOf(traveler("included")), q, zone)
        listOf("Flight HA102", "Shanghai → Beijing · Direct", "2027-03-01T19:00:00+08:00",
            "2027-03-01T22:00:00+08:00", "economy · Basic · 1 traveler(s)", "seat window",
            "7 kg cabin bag; 0 kg checked baggage", "Insurance: None", "Total: USD 176.00").forEach {
            assertTrue("Missing $it in $summary", summary.contains(it))
        }
        assertFalse(summary.contains("Private Name"))
        assertFalse(summary.contains("1234"))
    }

    @Test fun `accepted delay baggage and insurance are represented per traveler`() {
        val delayed = trip.copy(delay_min = 30, stops = 1)
        val q = FlightFarePolicy.quote(delayed, "basic", listOf("included", "checked_20"), "delay")
        val summary = ticketCheckoutSummary(order(q), delayed, listOf(traveler("included"), traveler("checked_20", "aisle")), q, zone)
        assertTrue(summary.contains("2027-03-01T22:30:00+08:00"))
        assertTrue(summary.contains("1 stop(s)"))
        assertTrue(summary.contains("Traveler 2: seat aisle; 7 kg cabin bag; 20 kg checked baggage"))
        assertTrue(summary.contains("Insurance: Flight delay cover"))
        assertTrue(summary.contains("Total: USD 394.00"))
    }
}
