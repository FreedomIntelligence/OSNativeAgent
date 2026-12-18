package com.dynamicworld.ticketbooking.domain

import com.dynamicworld.ticketbooking.database.entities.Trip
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.OffsetDateTime
import java.time.ZoneId

class VariflightLocalPolicyTest {
    private val zone = ZoneId.of("Asia/Shanghai")

    @Test fun `price summary does not relabel dollar booking amounts as yuan`() {
        assertEquals("USD", VariflightLocalPolicy.PRICE_CURRENCY)
    }

    @Test
    fun `metropolitan and airport codes match the canonical flight cities`() {
        assertTrue(VariflightLocalPolicy.samePlace("Shanghai", "SHA"))
        assertTrue(VariflightLocalPolicy.samePlace("Beijing", "BJS"))
        assertTrue(VariflightLocalPolicy.samePlace("Beijing", "PEK"))
        assertTrue(VariflightLocalPolicy.samePlace("Beijing", "PKX"))
        assertFalse(VariflightLocalPolicy.samePlace("Beijing", "SHA"))
    }

    @Test
    fun `every returned station code and name composes with train inventory search`() {
        val trips = listOf(
            trip("G1", "Shanghai", "Hangzhou"),
            trip("G2", "Beijing", "Hefei"),
        )
        for (trip in trips) {
            val origins = VariflightLocalPolicy.matchingTrainStations(trip.origin, trips)
            val destinations = VariflightLocalPolicy.matchingTrainStations(trip.destination, trips)
            assertTrue(origins.isNotEmpty() && destinations.isNotEmpty())
            for (origin in origins) for (destination in destinations) {
                for (from in listOf(origin.code, origin.name, origin.city)) {
                    for (to in listOf(destination.code, destination.name, destination.city)) {
                        assertEquals("$from -> $to", listOf(trip), routes(trips, from, to))
                    }
                }
            }
        }
    }

    @Test
    fun `station locations in a trip resolve to the same city inventory`() {
        val trip = trip("G1", "上海虹桥站", "HZH")
        assertEquals(listOf(trip), routes(listOf(trip), "SHH", "杭州东站"))
        assertEquals(listOf(trip), routes(listOf(trip), "Shanghai", "Hangzhou"))
        assertEquals(2, VariflightLocalPolicy.matchingTrainStations("上海", listOf(trip)).size)
    }

    @Test
    fun `new inventory cities need no hand maintained station aliases`() {
        val trip = trip("G1", "Nanjing", "Suzhou")
        val origin = VariflightLocalPolicy.matchingTrainStations("Nanjing", listOf(trip)).single()
        val destination = VariflightLocalPolicy.matchingTrainStations("Suzhou", listOf(trip)).single()
        val changedInventory = listOf(trip("G2", "Wuhan", "Changsha"), trip)

        assertEquals(origin, VariflightLocalPolicy.matchingTrainStations("Nanjing", changedInventory).single())
        assertEquals(listOf(trip), routes(changedInventory, origin.code, destination.code))
        assertEquals(listOf(trip), routes(changedInventory.reversed(), origin.name, destination.name))
    }

    @Test
    fun `resolved stations read updated seats and prices from current inventory`() {
        val original = trip("G1", "Shanghai", "Hangzhou").copy(seats_left = 1, price = 55.0)
        val origin = VariflightLocalPolicy.matchingTrainStations("上海", listOf(original)).first().code
        val destination = VariflightLocalPolicy.matchingTrainStations("杭州", listOf(original)).first().code
        assertEquals(listOf(original), routes(listOf(original), origin, destination))

        val updated = original.copy(seats_left = 4, price = 40.0, resource_version = 2)
        assertEquals(listOf(updated), routes(listOf(updated), origin, destination))
        assertEquals(emptyList<Trip>(), routes(emptyList(), origin, destination))
    }

    @Test
    fun `station resolution keeps date mode and route filters and does not widen flight aliases`() {
        val train = trip("G1", "Shanghai", "Hangzhou")
        val flight = train.copy(trip_id = "F1", mode = "flight")
        val tomorrow = train.copy(trip_id = "G2", depart_ts = train.depart_ts + 86_400_000)
        val otherRoute = trip("G3", "Beijing", "Hangzhou")
        val trips = listOf(otherRoute, flight, tomorrow, train)

        assertEquals(listOf(train), routes(trips, "aoh", "杭州东站"))
        assertEquals(emptyList<Trip>(), routes(trips, "unknown-station", "Hangzhou"))
        assertEquals(emptyList<Trip>(), routes(trips, "Shanghai", "unknown-station"))
        assertEquals(listOf(flight), routes(trips, "SHA", "HGH", "flight"))
        assertEquals(emptyList<Trip>(), routes(trips, "AOH", "HZH", "flight"))
    }

    private fun routes(trips: List<Trip>, origin: String, destination: String, mode: String = "train") =
        VariflightLocalPolicy.matchingRouteTrips(trips, mode, origin, destination, "2027-07-13", zone)

    private fun trip(id: String, origin: String, destination: String): Trip {
        val departAt = OffsetDateTime.parse("2027-07-13T07:00:00+08:00").toInstant().toEpochMilli()
        return Trip(
            trip_id = id, mode = "train", carrier = "Railway", origin = origin, destination = destination,
            depart_ts = departAt, arrive_ts = departAt + 3_600_000, duration_min = 60,
            cabin_class = "second", price = 55.0, last_updated_at = departAt - 86_400_000,
        )
    }

    @Test
    fun `trip response renders scheduled and effective times in the phone timezone`() {
        val zone = ZoneId.of("Asia/Shanghai")
        val departAt = 1_815_220_800_000L
        val arriveAt = 1_815_231_600_000L
        val delayMinutes = 30

        assertEquals("2027-07-10T20:00:00+08:00", VariflightLocalPolicy.localDateTime(departAt, zone))
        assertEquals("2027-07-10T23:00:00+08:00", VariflightLocalPolicy.localDateTime(arriveAt, zone))
        assertEquals(
            "2027-07-10T20:30:00+08:00",
            VariflightLocalPolicy.localDateTime(
                TicketWorldPolicy.effectiveDepartAt(departAt, delayMinutes),
                zone,
            ),
        )
        assertEquals(
            "2027-07-10T23:30:00+08:00",
            VariflightLocalPolicy.localDateTime(
                TicketWorldPolicy.effectiveArriveAt(arriveAt, delayMinutes),
                zone,
            ),
        )
    }
}
