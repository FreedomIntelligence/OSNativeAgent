package com.dynamicworld.ticketbooking.domain

import android.app.appsearch.GenericDocument
import android.content.Context
import com.dynamicworld.ticketbooking.database.TicketDatabase
import com.google.gson.Gson
import org.json.JSONArray
import org.json.JSONObject

/** The GUI and these public AppFunctions use the same quote and commit boundary. */
class TicketCommerceFunctions(private val context: Context, private val db: TicketDatabase,
    private val service: TicketDomainService = TicketDomainService(context, db)) {
    private val gson = Gson()
    /** Malformed JSON arguments (baggage_json, request_json) are caller errors: invalid argument, not app failure. */
    suspend fun execute(function: String, args: GenericDocument): JSONObject = try {
        publicResult(dispatch(function, args))
    } catch (error: org.json.JSONException) {
        throw IllegalArgumentException("invalid_json_argument: ${error.message.orEmpty().take(200)}")
    }

    private suspend fun dispatch(function: String, args: GenericDocument): JSONObject {
        fun string(name: String): String = args.getPropertyString(name).orEmpty().also { require(it.length <= 32_000) { "argument_too_long" } }
        fun trip() = db.tripDao().getById(string("trip_id")) ?: throw IllegalArgumentException("trip_not_found")
        return when (function) {
            "listFareOptions" -> {
                val t = trip(); val c = FlightFarePolicy.catalog(t) ?: throw IllegalArgumentException("fare_unavailable")
                JSONObject().put("trip_id", t.trip_id).put("currency", "USD").put("resource_version", t.resource_version)
                    .put("seats_left", t.seats_left).put("status", t.service_status)
                    .put("fares", JSONArray().also { a -> c.fares.forEach { f ->
                        a.put(JSONObject(gson.toJson(f)).put("unit_price_minor", FlightFarePolicy.minor(t.price) + f.extraMinor)
                            .put("baggage_rules", FlightFarePolicy.baggageRules(f)).put("change_rules", FlightFarePolicy.changeRules(f))
                            .put("refund_rules", FlightFarePolicy.refundRules(f)))
                    } }).put("checked20_minor", c.checked20Minor).put("checked30_minor", c.checked30Minor)
                    .put("insurance", JSONArray(gson.toJson(c.insurance)))
            }
            "quoteBooking" -> {
                val selections = JSONArray(string("baggage_json"))
                val quote = FlightFarePolicy.quote(trip(), string("fare_id"), List(selections.length()) { selections.getString(it) }, string("insurance_id").ifBlank { "none" })
                JSONObject(FlightFarePolicy.json(quote))
            }
            "bookTicket" -> {
                val input = JSONObject(string("request_json"))
                val rows = input.getJSONArray("travelers")
                require(rows.length() in 1..6) { "invalid_traveler_count" }
                val travelers = List(rows.length()) { i -> rows.getJSONObject(i).let { t ->
                    TicketTravelerSpec(profileId = t.optString("profile_id"), name = t.optString("name"),
                        documentType = t.optString("document_type"),
                        documentNumber = t.optString("document_number"),
                        seatPreference = t.optString("seat_preference", "no_preference"), baggageSelection = t.getString("baggage_selection"),
                        loyaltyLabel = t.optString("loyalty_label"))
                } }
                val result = service.book(tripId = input.getString("trip_id"), travelers = travelers, actor = "appfunction",
                    contactEmail = input.getString("contact_email"), policyAcknowledged = input.optBoolean("policy_acknowledged", false),
                    fareId = input.getString("fare_id").also { require(it.isNotBlank()) }, insuranceId = input.optString("insurance_id", "none"),
                    quoteToken = string("quote_token"), requestId = string("request_id"))
                JSONObject(gson.toJson(result))
            }
            "listTravelerProfiles" -> JSONObject().put("items", JSONArray().also { a ->
                db.travelerProfileDao().getAll().forEach { profile -> a.put(JSONObject(gson.toJson(profile))) }
            })
            "listTicketOrders" -> JSONObject().put("items", JSONArray().also { a ->
                db.ticketOrderDao().getAll().take(100).forEach { order ->
                    a.put(JSONObject(gson.toJson(order)).put("travelers", JSONArray(gson.toJson(db.orderTravelerDao().getForOrder(order.order_id)))))
                }
            })
            else -> throw IllegalArgumentException("unknown_function")
        }
    }

    /** Read/list receipts identify a credential by its suffix, never return the full stored number. */
    internal fun publicResult(value: JSONObject): JSONObject {
        fun visit(node: Any?) {
            when (node) {
                is JSONObject -> {
                    if (node.has("document_number")) {
                        val number = node.optString("document_number")
                        node.put("document_complete", number.isNotBlank())
                        if (number.isNotBlank()) node.put("document_last4", TravelDocumentPolicy.last4(number))
                        node.remove("document_number")
                    }
                    node.keys().asSequence().toList().forEach { visit(node.opt(it)) }
                }
                is JSONArray -> (0 until node.length()).forEach { visit(node.opt(it)) }
            }
        }
        visit(value)
        return value
    }
    companion object { val functions = setOf("listFareOptions", "quoteBooking", "bookTicket", "listTicketOrders", "listTravelerProfiles") }
}
