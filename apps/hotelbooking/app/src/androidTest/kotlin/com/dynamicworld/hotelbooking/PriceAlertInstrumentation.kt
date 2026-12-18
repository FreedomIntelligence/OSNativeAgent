package com.dynamicworld.hotelbooking

import android.app.Activity
import android.app.Instrumentation
import android.app.NotificationManager
import android.os.Bundle
import com.dynamicworld.pricealerts.*
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

/** Isolated store; does not reset or modify the user's catalogue, saved items or subscriptions. */
class PriceAlertInstrumentation: Instrumentation() {
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }
    override fun onStart() {
        val result = Bundle()
        try {
            runBlocking {
                val roomDb = androidx.room.Room.inMemoryDatabaseBuilder(targetContext, com.dynamicworld.hotelbooking.database.AppDatabase::class.java).build()
                try {
                    roomDb.appRuntimeStateDao().insert(com.dynamicworld.hotelbooking.database.entities.AppRuntimeState("logical_time_ms", "1815206400000"))
                    roomDb.hotelDao().insert(com.dynamicworld.hotelbooking.database.entities.Hotel(910001, "Alert probe hotel", "Probe", 4.0, 100.0, "[]", 4, true))
                    roomDb.roomOfferDao().insert(com.dynamicworld.hotelbooking.database.entities.RoomOffer("alert-probe-room", 910001, "Twin", "Twin", 2, 100.0, 4, false, "Flexible", "", "", updated_at=1))
                    roomDb.roomNightInventoryDao().upsertAll(listOf(
                        com.dynamicworld.hotelbooking.database.entities.RoomNightInventory("alert-probe-room", "2027-07-14", 100.0, 4, 4, updated_at=1),
                        com.dynamicworld.hotelbooking.database.entities.RoomNightInventory("alert-probe-room", "2027-07-15", 120.0, 4, 4, updated_at=1)))
                    val hotelSource = com.dynamicworld.hotelbooking.domain.HotelAlertSource(targetContext, roomDb)
                    val stay = JSONObject().put("offer_id", "alert-probe-room").put("start_date", "2027-07-14").put("end_date", "2027-07-16").put("quantity", 2).put("guests", 3)
                    check(hotelSource.snapshot(stay).priceMinor == 44000L)
                    check(hotelSource.snapshot(stay).available)
                    roomDb.roomNightInventoryDao().upsert(com.dynamicworld.hotelbooking.database.entities.RoomNightInventory("alert-probe-room", "2027-07-15", 90.0, 4, 1, updated_at=2))
                    check(hotelSource.snapshot(stay).priceMinor == 38000L)
                    check(!hotelSource.snapshot(stay).available)
                    check(runCatching { hotelSource.snapshot(JSONObject(stay.toString()).put("guests", 5)) }.isFailure)
                } finally { roomDb.close() }
                var current = OfferSnapshot(22000, true, "probe offer")
                var brokenQuantity: Int? = null
                val favoriteKeys = mutableSetOf<String>()
                val source = object: AlertSource {
                    override val kind = "product"
                    override suspend fun savedKeys() = favoriteKeys.toSet()
                    override suspend fun setSaved(key: String, saved: Boolean) { if (saved) favoriteKeys.add(key) else favoriteKeys.remove(key) }
                    override suspend fun clearSaved() { favoriteKeys.clear() }
                    override suspend fun offers() = listOf(AlertOffer("probe", "Price alert probe", "USD"))
                    override suspend fun snapshot(spec: JSONObject): OfferSnapshot {
                        check(spec.optInt("quantity") != brokenQuantity) { "source temporarily unavailable" }
                        return current
                    }
                }
                val name = "price_alerts_instrumentation.db"
                val alerts = PriceAlerts(targetContext, source, name)
                val manager = targetContext.getSystemService(NotificationManager::class.java)
                alerts.reset()
                try {
                    val spec = JSONObject().put("offer_id", "probe").put("currency", "USD").put("mode", "below_price").put("maximum_price_minor", 20000)
                    val first = alerts.subscribe(spec)
                    val id = first.getString("subscription_id")
                    check("probe" in favoriteKeys)
                    check(alerts.savedItems().getJSONArray("items").getJSONObject(0).getJSONArray("alerts").length() == 1)
                    check(alerts.subscribe(spec).getString("subscription_id") == id)
                    check(PriceAlerts(targetContext, source, name).list().getJSONArray("items").length() == 1)
                    check(manager.activeNotifications.none { it.tag == id })
                    current = OfferSnapshot(20000, true, "probe offer"); alerts.evaluate()
                    check(manager.activeNotifications.none { it.tag == id })
                    current = OfferSnapshot(19000, true, "probe offer"); alerts.evaluate()
                    check(manager.activeNotifications.any { it.tag == id })
                    manager.cancel(id, 1); alerts.evaluate()
                    check(manager.activeNotifications.none { it.tag == id }) // repeated event cannot re-notify
                    current = current.copy(available = false); alerts.evaluate()
                    check(manager.activeNotifications.none { it.tag == id })
                    current = current.copy(available = true); alerts.evaluate()
                    check(manager.activeNotifications.any { it.tag == id })
                    alerts.cancel(id); alerts.cancel(id)
                    check(alerts.list().getJSONArray("items").length() == 0)
                    check("probe" in favoriteKeys) // turning a reminder off keeps the favorite
                    current = current.copy(priceMinor = 18000); alerts.evaluate()
                    check(manager.activeNotifications.none { it.tag == id })
                    val any = alerts.subscribe(JSONObject().put("offer_id", "probe").put("currency", "USD").put("mode", "any_change")).getString("subscription_id")
                    check(manager.activeNotifications.none { it.tag == any })
                    current = current.copy(detail = "changed stock"); alerts.evaluate()
                    check(manager.activeNotifications.any { it.tag == any })
                    val other = alerts.subscribe(JSONObject().put("offer_id", "probe").put("currency", "USD").put("mode", "any_change").put("quantity", 2)).getString("subscription_id")
                    manager.cancel(any, 1)
                    brokenQuantity = 1
                    current = current.copy(priceMinor = 17000)
                    alerts.evaluate()
                    check(manager.activeNotifications.any { it.tag == other })
                    check(alerts.list().getJSONArray("items").let { rows -> (0 until rows.length()).any { rows.getJSONObject(it).has("evaluation_error") } })
                    brokenQuantity = null
                    alerts.evaluate()
                    check(manager.activeNotifications.any { it.tag == any })
                    check(alerts.list().getJSONArray("items").let { rows -> (0 until rows.length()).none { rows.getJSONObject(it).has("evaluation_error") } })
                    check(runCatching { alerts.subscribe(JSONObject().put("offer_id", "missing").put("mode", "any_change").put("currency", "USD")) }.isFailure)
                    check(runCatching { alerts.subscribe(JSONObject().put("offer_id", "probe").put("mode", "below_price").put("currency", "USD").put("maximum_price_minor", -1)) }.isFailure)
                    alerts.setSavedItem("probe", true, JSONObject().put("enabled", false))
                    check(alerts.list().getJSONArray("items").length() == 0 && "probe" in favoriteKeys)
                    alerts.setSavedItem("probe", true, spec)
                    alerts.setSavedItem("probe", true, JSONObject(spec.toString()).put("maximum_price_minor", 16000))
                    check(alerts.list().getJSONArray("items").length() == 1) // editing replaces the same target only
                    alerts.setSavedItem("probe", false)
                    check(alerts.savedItems().getJSONArray("items").length() == 0)
                    check(alerts.list().getJSONArray("items").length() == 0)
                    current = current.copy(priceMinor = 15000); alerts.evaluate()
                    check(manager.activeNotifications.none { it.tag == id || it.tag == any || it.tag == other })
                    check(PriceAlerts(targetContext, source, name).savedItems().getJSONArray("items").length() == 0)
                } finally { alerts.reset(); targetContext.deleteDatabase(name) }
            }
            result.putString("price_alerts", "passed: persistence, idempotency, threshold, equality, stock, deduplication, cancellation, validation")
            finish(Activity.RESULT_OK, result)
        } catch (failure: Throwable) {
            result.putString("failure", failure.stackTraceToString()); finish(Activity.RESULT_CANCELED, result)
        }
    }
}
