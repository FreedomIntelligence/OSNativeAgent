package com.dynamicworld.ticketbooking.domain

import android.content.Context
import com.dynamicworld.ticketbooking.database.TicketDatabase
import com.dynamicworld.pricealerts.*
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToLong

fun ticketPriceAlerts(context: Context) = PriceAlerts(context, TicketAlertSource(context))
class TicketAlertSource(private val context: Context, private val db: TicketDatabase = TicketDatabase.getDatabase(context)): AlertSource {
    override val kind = "flight"
    private val saved get() = context.getSharedPreferences("saved_flights", Context.MODE_PRIVATE)
    override suspend fun savedKeys() = saved.getStringSet("ids", emptySet()).orEmpty().toSet()
    override suspend fun setSaved(key: String, saved: Boolean) {
        val next = savedKeys().toMutableSet()
        if (saved) next.add(key) else next.remove(key)
        check(this.saved.edit().putStringSet("ids", next).commit())
    }
    override suspend fun clearSaved() { check(saved.edit().clear().commit()) }
    override suspend fun offers() = db.tripDao().getAll().filter { it.mode == "flight" }.map {
        AlertOffer(it.trip_id, "${it.trip_id} · ${it.origin} → ${it.destination} · ${it.cabin_class}", "USD",
            TicketDomainService(context, db).flightDate(it), subtitle = "${it.carrier} · ${TicketDomainService(context, db).flightDate(it)}",
            priceMinor = (it.price * 100).roundToLong(), available = it.seats_left > 0 && it.service_status in setOf("scheduled", "boarding", "delayed"))
    }
    override suspend fun snapshot(spec: JSONObject): OfferSnapshot {
        LocalDate.parse(spec.getString("start_date"))
        require(spec.optString("end_date").isEmpty()) { "Flights use departure date only" }
        val trip = db.tripDao().getById(spec.getString("offer_id")) ?: return OfferSnapshot(null, false, "Flight removed")
        require(trip.mode == "flight") { "Select a flight" }
        val date = TicketDomainService(context, db).flightDate(trip)
        val quantity = spec.getInt("quantity")
        return OfferSnapshot((trip.price * quantity * 100).roundToLong(), date == spec.getString("start_date") && trip.seats_left >= quantity && trip.service_status in setOf("scheduled", "boarding", "delayed"),
            "$quantity traveler(s); departure $date; ${trip.service_status}; delay ${trip.delay_min} min; gate ${trip.terminal}; arrival ${trip.arrival_terminal}; seats ${trip.seats_left}; depart ${trip.depart_ts}; arrive ${trip.arrive_ts}")
    }
}
