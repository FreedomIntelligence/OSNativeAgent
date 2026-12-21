package com.dynamicworld.ticketbooking.domain

import com.dynamicworld.ticketbooking.database.entities.Trip
import com.google.gson.Gson
import java.math.BigDecimal
import java.math.RoundingMode
import java.security.MessageDigest

/** Public, mutable App inventory. Prices are USD minor units, per traveler. */
data class FlightFare(
    val id: String,
    val title: String,
    val extraMinor: Long,
    val cabinKg: Int,
    val checkedKg: Int,
    val refundable: Boolean,
    val changeFeeMinor: Long,
)
data class FlightInsurance(val id: String, val title: String, val premiumMinor: Long, val terms: String)
data class FlightFareCatalog(
    val fares: List<FlightFare>,
    val checked20Minor: Long = 3000,
    val checked30Minor: Long = 4500,
    val insurance: List<FlightInsurance> = emptyList(),
)
data class FlightBaggage(val selection: String, val checkedKg: Int, val extraMinor: Long)
data class FlightBookingQuote(
    val tripId: String,
    val tripVersion: Int,
    val currency: String,
    val fare: FlightFare,
    val unitFareMinor: Long,
    val travelerCount: Int,
    val baggage: List<FlightBaggage>,
    val insurance: FlightInsurance?,
    val fareTotalMinor: Long,
    val baggageTotalMinor: Long,
    val insuranceTotalMinor: Long,
    val totalMinor: Long,
    val token: String,
)

object FlightFarePolicy {
    private val gson = Gson()
    // Written only when creating/migrating inventory, never used as a read fallback.
    fun initialCatalog(mode: String): String = if (mode != "flight") "" else gson.toJson(FlightFareCatalog(
        fares = listOf(
            FlightFare("basic", "Basic", 0, 7, 0, false, 5000),
            FlightFare("standard", "Baggage included · 20 kg", 2500, 7, 20, true, 3000),
            FlightFare("flex", "Flexible · 30 kg", 5500, 7, 30, true, 0),
        ),
        insurance = listOf(
            FlightInsurance("delay", "Flight delay cover", 600,
                "Delay of 4 hours or more: $100 per insured traveler. Carrier cancellation is excluded. A claim and carrier evidence are required; payment is not automatic. Premium refundable if the booking is cancelled before departure."),
            FlightInsurance("travel", "Delay & baggage cover", 1400,
                "Delay of 4 hours or more: $100; checked baggage loss: up to $500 per insured traveler. Personal items and pre-existing damage excluded. A claim with evidence is required. Premium refundable if cancelled before departure."),
        ),
    ))

    fun catalog(trip: Trip): FlightFareCatalog? {
        if (trip.mode != "flight" || trip.fare_options_json.isBlank()) return null
        return runCatching { gson.fromJson(trip.fare_options_json, FlightFareCatalog::class.java).also { c ->
            require(c.fares.isNotEmpty() && c.fares.size <= 20 && c.fares.map { it.id }.distinct().size == c.fares.size)
            require(c.fares.all { it.id.isNotBlank() && it.extraMinor >= 0 && it.cabinKg >= 0 && it.checkedKg in setOf(0, 20, 30) && it.changeFeeMinor >= 0 })
            require(c.checked20Minor >= 0 && c.checked30Minor >= c.checked20Minor)
            require(c.insurance.all { it.id.isNotBlank() && it.premiumMinor >= 0 } && c.insurance.map { it.id }.distinct().size == c.insurance.size)
        } }.getOrNull()
    }

    fun minor(value: Double): Long {
        require(value.isFinite() && value >= 0) { "invalid_price" }
        return BigDecimal.valueOf(value).setScale(2, RoundingMode.HALF_UP).movePointRight(2).longValueExact()
    }
    fun hash(value: String): String = MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
    fun json(quote: FlightBookingQuote): String = gson.toJson(quote)
    fun saved(json: String): FlightBookingQuote? = if (json.isBlank()) null else runCatching { gson.fromJson(json, FlightBookingQuote::class.java) }.getOrNull()
    fun baggageLabel(kg: Int): String = if (kg == 0) "No checked baggage" else "1 checked bag · $kg kg"
    fun baggageRules(fare: FlightFare): String = "Personal item + ${fare.cabinKg} kg cabin bag; ${baggageLabel(fare.checkedKg).lowercase()}"
    fun changeRules(fare: FlightFare): String = if (fare.changeFeeMinor == 0L) "No change fee before departure; fare difference applies" else "Changes before departure: $${"%.2f".format(fare.changeFeeMinor / 100.0)} per traveler + fare difference"
    fun refundRules(fare: FlightFare): String = if (fare.refundable) "Full refund before departure; no refund after departure" else "Non-refundable after payment; carrier cancellations remain eligible for refund"

    fun baggage(catalog: FlightFareCatalog, fare: FlightFare, selection: String): FlightBaggage {
        val kg = when (selection) {
            "included", "personal_item", "cabin_bag" -> fare.checkedKg
            "checked_bag", "checked_20" -> maxOf(20, fare.checkedKg)
            "checked_30" -> 30
            else -> throw IllegalArgumentException("invalid_baggage")
        }
        fun fee(k: Int): Long = when (k) { 20 -> catalog.checked20Minor; 30 -> catalog.checked30Minor; else -> 0 }
        return FlightBaggage(selection, kg, (fee(kg) - fee(fare.checkedKg)).coerceAtLeast(0))
    }

    fun quote(trip: Trip, fareId: String, selections: List<String>, insuranceId: String): FlightBookingQuote {
        require(selections.size in 1..6) { "invalid_traveler_count" }
        val c = catalog(trip) ?: throw IllegalArgumentException("fare_unavailable")
        val fare = c.fares.singleOrNull { it.id == fareId } ?: throw IllegalArgumentException("fare_unavailable")
        val bags = selections.map { baggage(c, fare, it) }
        val insurance = if (insuranceId.isBlank() || insuranceId == "none") null else c.insurance.singleOrNull { it.id == insuranceId }
            ?: throw IllegalArgumentException("insurance_unavailable")
        val unit = Math.addExact(minor(trip.price), fare.extraMinor)
        val fareTotal = Math.multiplyExact(unit, selections.size.toLong())
        val bagTotal = bags.fold(0L) { sum, bag -> Math.addExact(sum, bag.extraMinor) }
        val insuranceTotal = Math.multiplyExact(insurance?.premiumMinor ?: 0L, selections.size.toLong())
        val total = Math.addExact(Math.addExact(fareTotal, bagTotal), insuranceTotal)
        val token = hash(gson.toJson(listOf(trip.trip_id, trip.resource_version, trip.price, trip.fare_options_json, fareId, selections, insuranceId)))
        return FlightBookingQuote(trip.trip_id, trip.resource_version, "USD", fare, unit, selections.size, bags, insurance, fareTotal, bagTotal, insuranceTotal, total, token)
    }
}
