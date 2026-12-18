package com.dynamicworld.ticketbooking

import android.app.Activity
import android.app.Instrumentation
import android.app.appsearch.GenericDocument
import android.os.Bundle
import androidx.room.Room
import com.dynamicworld.ticketbooking.database.TicketDatabase
import com.dynamicworld.ticketbooking.database.entities.AppRuntimeState
import com.dynamicworld.ticketbooking.database.entities.TravelerProfile
import com.dynamicworld.ticketbooking.database.entities.Trip
import com.dynamicworld.ticketbooking.domain.*
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/** Isolated Room and public API checks: no product rows or real payments are changed. */
class TravelDocumentInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }

    override fun onStart() {
        val result = Bundle()
        val db = Room.inMemoryDatabaseBuilder(targetContext, TicketDatabase::class.java).build()
        val alerts = com.dynamicworld.pricealerts.PriceAlerts(targetContext, TicketAlertSource(targetContext, db), "ticket_document_probe.db")
        try {
            runBlocking {
                val now = System.currentTimeMillis()
                TicketResetGate.abortReset("document_probe")
                db.appRuntimeStateDao().insert(AppRuntimeState("reset_generation", "document_probe"))
                db.appRuntimeStateDao().insert(AppRuntimeState("logical_time_ms", now.toString()))
                val trip = Trip("document-probe", "flight", "Probe Air", "Origin", "Destination", now + 86400000,
                    now + 90000000, 60, "economy", 176.0, seats_left = 9,
                    fare_options_json = FlightFarePolicy.initialCatalog("flight"), last_updated_at = now)
                db.tripDao().insert(trip)
                val service = TicketDomainService(targetContext, db, alerts, paymentDispatch = { _, _ -> false })
                val api = TicketCommerceFunctions(targetContext, db, service)
                fun arguments(request: JSONObject, token: String, id: String): GenericDocument =
                    GenericDocument.Builder<GenericDocument.Builder<*>>("probe", id, "args")
                        .setPropertyString("request_json", request.toString()).setPropertyString("quote_token", token)
                        .setPropertyString("request_id", id).build()
                fun request(traveler: JSONObject) = JSONObject().put("trip_id", trip.trip_id).put("fare_id", "basic")
                    .put("insurance_id", "none").put("contact_email", "probe@example.test")
                    .put("policy_acknowledged", true).put("travelers", JSONArray().put(traveler))
                fun currentQuote() = FlightFarePolicy.quote(db.tripDao().getById(trip.trip_id)!!, "basic", listOf("included"), "none")
                fun traveler(number: String) = JSONObject().put("name", "Document Probe").put("document_type", "national_id")
                    .put("document_number", number).put("baggage_selection", "included")

                // A four-character suffix cannot create an order, reserve inventory or queue a payment.
                val suffixOnly = traveler("").put("document_last4", "002X")
                check(!api.execute("bookTicket", arguments(request(suffixOnly), currentQuote().token, "suffix-only")).getBoolean("accepted"))
                check(db.ticketOrderDao().getAll().isEmpty() && db.tripDao().getById(trip.trip_id)!!.seats_left == 9)
                val badChecksum = traveler("110105194912310020")
                check(!api.execute("bookTicket", arguments(request(badChecksum), currentQuote().token, "bad-checksum")).getBoolean("accepted"))
                check(db.ticketOrderDao().getAll().isEmpty())

                // Full credentials survive the transaction; an independently supplied suffix is irrelevant.
                val full = "11010519491231002X"
                val validRequest = request(traveler(full).put("document_last4", "0000"))
                val token = currentQuote().token
                val receipt = api.execute("bookTicket", arguments(validRequest, token, "full-document"))
                check(receipt.getBoolean("accepted"))
                check(!receipt.toString().contains(full))
                val order = db.ticketOrderDao().getAll().single()
                check(order.document_number == full && order.document_last4 == "002X")
                check(db.orderTravelerDao().getForOrder(order.order_id).single().document_number == full)
                check(api.execute("bookTicket", arguments(validRequest, token, "full-document")).getBoolean("duplicate"))
                check(db.ticketOrderDao().getAll().size == 1 && db.tripDao().getById(trip.trip_id)!!.seats_left == 8)
                val listed = api.execute("listTicketOrders", GenericDocument.Builder<GenericDocument.Builder<*>>("probe", "list", "args").build())
                check(!listed.toString().contains(full))
                check(listed.getJSONArray("items").getJSONObject(0).getJSONArray("travelers").getJSONObject(0).getBoolean("document_complete"))

                // Saved profiles resolve credentials locally. Old suffix-only profiles cannot silently book.
                val passport = "E1234A123"
                val saved = TravelerProfile("saved-probe", "Saved Probe", "passport", "", "probe@example.test",
                    "window", "included", document_number = passport)
                check(service.saveTravelerProfile(saved))
                check(db.travelerProfileDao().getAll().single().document_last4 == "A123")
                db.travelerProfileDao().upsert(saved.copy(traveler_id = "legacy-probe", document_number = "", document_last4 = "A123"))
                val profiles = api.execute("listTravelerProfiles", GenericDocument.Builder<GenericDocument.Builder<*>>("probe", "profiles", "args").build())
                check(!profiles.toString().contains(passport))
                val savedRequest = request(JSONObject().put("profile_id", "saved-probe").put("baggage_selection", "included"))
                check(api.execute("bookTicket", arguments(savedRequest, currentQuote().token, "saved-document")).getBoolean("accepted"))
                val legacyRequest = request(JSONObject().put("profile_id", "legacy-probe").put("baggage_selection", "included"))
                check(!api.execute("bookTicket", arguments(legacyRequest, currentQuote().token, "legacy-document")).getBoolean("accepted"))
                check(db.ticketOrderDao().getAll().size == 2)
                check(!service.saveTravelerProfile(saved.copy(document_number = "A123")))
            }
            result.putString("travel_documents", "passed")
            finish(Activity.RESULT_OK, result)
        } catch (failure: Throwable) {
            result.putString("failure", android.util.Log.getStackTraceString(failure))
            finish(Activity.RESULT_CANCELED, result)
        } finally {
            db.close()
            targetContext.deleteDatabase("ticket_document_probe.db")
        }
    }
}
