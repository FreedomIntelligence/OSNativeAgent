package com.phoneuse.mdidi.data

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import com.phoneuse.mdidi.appfunctions.RideAppFunctionCodec
import org.json.JSONArray
import org.json.JSONObject
import java.util.Collections
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

/** Uses uniquely named records and removes only those records in finally. */
class ReliabilityInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }
    override fun onStart() {
        val result = Bundle()
        val prefix = "reliability-${System.nanoTime()}"
        val databaseName = "$prefix.db"
        val helper = AppDatabase(targetContext, databaseName)
        var resultCode = Activity.RESULT_CANCELED
        try {
            val now = System.currentTimeMillis()
            val booking = RideBooking("scheduled", now + 3600000, "Asia/Shanghai")
            fun create(db: AppDatabase, suffix: String, signature: String = "booking", request: String = "$prefix-$suffix") = db.callRide(
                booking.label(), "快车", "北京大学-西门", "颐和园路5号", "北京站", "北京站",
                30.0, "$prefix-$suffix", 5.0, 15, booking, request, signature)
            val orderId = create(helper, "scheduled").toInt()
            val stored = helper.getRideOrder(orderId)!!
            check(stored.booking == booking && stored.status == RideStatePolicy.SCHEDULED)
            check(create(helper, "scheduled").toInt() == orderId)
            helper.cancelRideOrder(orderId, "验收取消")
            check(create(helper, "scheduled").toInt() == orderId) { "same request created another ride after cancellation" }
            try { create(helper, "scheduled", "changed"); error("conflicting request accepted") }
            catch (_: IllegalArgumentException) { }

            val liveId = create(helper, "early").toInt()
            val accepted = helper.applyOrderStatusEvent("$prefix-accept", liveId, RideStatePolicy.ACCEPTED,
                "张师傅", "京A12345", now, "accept")
            check(accepted.outcome == "accepted")
            val early = helper.applyOrderStatusEvent("$prefix-early", liveId, RideStatePolicy.ARRIVED,
                null, null, now + 1, "early")
            check(early.outcome == "rejected" && early.reason == "scheduled_time_not_reached")
            check(helper.getRideOrder(liveId)!!.status == RideStatePolicy.ACCEPTED)

            val gate = CountDownLatch(1)
            val ids = Collections.synchronizedList(mutableListOf<Long>())
            val failures = Collections.synchronizedList(mutableListOf<Throwable>())
            val workers = (1..4).map { thread {
                val db = AppDatabase(targetContext, databaseName)
                try { gate.await(); ids += create(db, "concurrent") } catch (failure: Throwable) { failures += failure }
                finally { db.close() }
            } }
            gate.countDown(); workers.forEach { it.join(15000) }
            check(workers.none { it.isAlive }) { "concurrent order creation deadlocked" }
            check(failures.isEmpty()) { failures.joinToString { it.stackTraceToString() } }
            check(ids.size == 4 && ids.toSet().size == 1) { "concurrent retries created different orders: $ids" }

            val seed = com.google.gson.Gson().fromJson(targetContext.assets.open("seed.json").bufferedReader().use { it.readText() }, SeedData::class.java)
            val domain = com.phoneuse.mdidi.domain.RideSkillDomainService(targetContext, helper,
                vehicleTypes = { seed.vehicle_types }, locations = { seed.locations })
            val city = seed.locations.first { it.category != "airport" && it.latitude != null && it.longitude != null }
            val airport = seed.locations.first { it.category == "airport" && it.latitude != null && it.longitude != null }
            fun quote(from: Location, to: Location) = domain.prepareQuote(from.name, from.address,
                RidePoint(from.latitude!!, from.longitude!!), to.name, to.address, RidePoint(to.latitude!!, to.longitude!!))
            val dropQuote = quote(city, airport)
            val drop = domain.createOrderFromPreparedQuote(dropQuote, dropQuote.products.first().productCategory,
                booking = RideBooking("airport_dropoff", now + 7200000, "Asia/Shanghai", airport.name), requestId = "$prefix-dropoff")
            val dropId = drop.getJSONObject("structuredContent").getString("orderId")
            val projected = domain.queryOrder(dropId).getJSONObject("structuredContent")
            check(projected.getString("serviceKind") == "airport_dropoff" && projected.getLong("scheduledAt") == now + 7200000)
            check(projected.getString("fromName") == city.name && projected.getString("toName") == airport.name)
            val pickupQuote = quote(airport, city)
            val pickup = domain.createOrderFromPreparedQuote(pickupQuote, pickupQuote.products.first().productCategory,
                booking = RideBooking("airport_pickup", null, "Asia/Shanghai", airport.name), requestId = "$prefix-pickup")
            val pickupState = domain.queryOrder(pickup.getJSONObject("structuredContent").getString("orderId")).getJSONObject("structuredContent")
            check(pickupState.getString("fromName") == airport.name && pickupState.getString("toName") == city.name)
            val pickupId = pickupState.getString("orderId").toInt()
            check(helper.applyOrderStatusEvent("$prefix-pickup-accept", pickupId, RideStatePolicy.ACCEPTED,
                "张师傅", "京A12345", now, "pickup-accept").outcome == "accepted")
            check(helper.applyDriverLocationEvent("$prefix-pickup-location", pickupId,
                airport.latitude!!, airport.longitude!!, 20, 8, now + 1, "pickup-location").outcome == "accepted")
            check(domain.driverLocation(pickupId.toString()).getJSONArray("content").toString().contains("8分钟"))
            domain.cancelOrder(pickupId.toString(), "Passenger cancelled")
            val closedLocation = domain.driverLocation(pickupId.toString())
            check(!closedLocation.getJSONObject("structuredContent").getBoolean("etaAvailable"))
            check(!closedLocation.getJSONArray("content").toString().contains("预计")) {
                "Cancelled ride still promises arrival time in its text while structured ETA is unavailable"
            }
            val beforeInvalid = helper.getUserOrders().size
            try {
                domain.createOrderFromPreparedQuote(dropQuote, dropQuote.products.first().productCategory,
                    booking = RideBooking("airport_pickup", null, "Asia/Shanghai", airport.name), requestId = "$prefix-wrong-direction")
                error("airport pickup accepted with airport as destination")
            } catch (_: IllegalArgumentException) { }
            check(helper.getUserOrders().size == beforeInvalid)

            val encoded = RideAppFunctionCodec.encode(JSONObject().put("content", JSONArray())
                .put("structuredContent", JSONObject().put("items", JSONArray()).put("etaAvailable", false)
                    .put("eta", JSONObject.NULL)), "test.response")
            check(encoded.getPropertyDocumentArray("content")!!.isEmpty())
            val structured = encoded.getPropertyDocument("structuredContent")!!
            check(structured.getPropertyDocumentArray("items")!!.isEmpty())
            check(!structured.getPropertyBoolean("etaAvailable") && "eta" !in structured.propertyNames)
            val wrongType = android.app.appsearch.GenericDocument.Builder<android.app.appsearch.GenericDocument.Builder<*>>("test", "bad", "test")
                .setPropertyBoolean("service_kind", true).build()
            try { RideAppFunctionCodec.scalarString(wrongType, "service_kind", 40, false); error("wrong type silently became immediate ride") }
            catch (_: IllegalArgumentException) { }
            val multiple = android.app.appsearch.GenericDocument.Builder<android.app.appsearch.GenericDocument.Builder<*>>("test", "multi", "test")
                .setPropertyString("service_kind", "immediate", "scheduled").build()
            try { RideAppFunctionCodec.scalarString(multiple, "service_kind", 40, false); error("multiple scalar values accepted") }
            catch (_: IllegalArgumentException) { }
            result.putInt("cases", 12)
            result.putString("reliability", "passed"); resultCode = Activity.RESULT_OK
        } catch (failure: Throwable) {
            result.putString("reliability", "failed"); result.putString("error", failure.stackTraceToString())
        } finally {
            try { helper.close(); targetContext.deleteDatabase(databaseName) }
            catch (cleanup: Throwable) {
                resultCode = Activity.RESULT_CANCELED
                result.putString("reliability", "failed")
                result.putString("cleanup_error", cleanup.stackTraceToString())
            }
        }
        finish(resultCode, result)
    }
}
