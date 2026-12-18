package com.dynamicworld.pricealerts

import com.dynamicworld.search.KeywordSearch

import android.app.*
import android.app.appsearch.GenericDocument
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.CancellationException
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/** Public App-owned offers. Neither the OS agent nor the evaluator owns this state. */
data class AlertOffer(val id: String, val title: String, val currency: String, val startDate: String = "",
    val favoriteId: String = id, val favoriteTitle: String = title, val subtitle: String = "",
    val priceMinor: Long? = null, val available: Boolean = true)
interface AlertSource {
    val kind: String
    suspend fun offers(): List<AlertOffer>
    suspend fun snapshot(spec: JSONObject): OfferSnapshot
    suspend fun savedKeys(): Set<String> = emptySet()
    suspend fun setSaved(key: String, saved: Boolean) { error("Favorites unavailable") }
    suspend fun clearSaved() {}
}

class PriceAlerts(private val context: Context, private val source: AlertSource, private val databaseName: String = "price_alerts.db") {
    private val db get() = Store(context, databaseName).writableDatabase
    private fun rows(): List<JSONObject> = db.use { database ->
        database.rawQuery("SELECT body FROM alerts ORDER BY id", null).use { c ->
            buildList { while (c.moveToNext()) add(JSONObject(c.getString(0))) }
        }
    }
    private fun write(row: JSONObject) { db.use { it.execSQL("INSERT OR REPLACE INTO alerts(id,body) VALUES(?,?)", arrayOf(row.getString("subscription_id"), row.toString())) } }
    private fun snapshotJson(s: OfferSnapshot) = JSONObject().put("price_minor", s.priceMinor ?: JSONObject.NULL).put("available", s.available).put("detail", s.detail)
    private fun readSnapshot(s: JSONObject) = OfferSnapshot(if (s.isNull("price_minor")) null else s.getLong("price_minor"), s.getBoolean("available"), s.getString("detail"))

    private fun offerJson(offer: AlertOffer) = JSONObject().put("offer_id", offer.id).put("title", offer.title)
        .put("currency", offer.currency).put("start_date", offer.startDate).put("favorite_id", offer.favoriteId)
        .put("favorite_title", offer.favoriteTitle).put("subtitle", offer.subtitle)
        .put("price_minor", offer.priceMinor ?: JSONObject.NULL).put("available", offer.available)

    suspend fun offers(query: String = ""): JSONObject = JSONObject().put("items", JSONArray(source.offers().filter {
        KeywordSearch.matches(query, listOf(it.title, it.id))
    }.map(::offerJson)))

    // One-time upgrade of existing reminders. Cancelling/removing never re-saves an item on a later read.
    private suspend fun migrateFavorites() {
        val prefs = context.getSharedPreferences("price_alert_migrations", Context.MODE_PRIVATE)
        if (prefs.getBoolean(databaseName + ":favorites_v1", false)) return
        val offers = source.offers().associateBy { it.id }
        for (row in rows()) {
            val offer = offers[row.getJSONObject("spec").getString("offer_id")]
            val key = offer?.favoriteId ?: row.getJSONObject("spec").getString("offer_id")
            if (offer != null) source.setSaved(key, true)
            row.put("favorite_id", key); write(row)
        }
        check(prefs.edit().putBoolean(databaseName + ":favorites_v1", true).commit())
        changed()
    }

    private suspend fun savedItemsLocked(): JSONObject {
        val offers = source.offers().groupBy { it.favoriteId }
        val alerts = rows()
        val keys = source.savedKeys() + alerts.map { it.optString("favorite_id") }
        return JSONObject().put("items", JSONArray(keys.filter { it.isNotBlank() }.map { key ->
            val options = offers[key].orEmpty()
            val matching = alerts.filter { row -> row.optString("favorite_id") == key || options.any { it.id == row.getJSONObject("spec").optString("offer_id") } }
            JSONObject().put("favorite_id", key).put("title", options.firstOrNull()?.favoriteTitle ?: matching.firstOrNull()?.optString("title") ?: "Item unavailable")
                .put("offers", JSONArray(options.map(::offerJson))).put("alerts", JSONArray(matching.map { it.put("notification_status", notificationStatus()) }))
                .put("available", options.any { it.available }).put("subtitle", options.firstOrNull()?.subtitle.orEmpty())
        }))
    }
    suspend fun savedItems(): JSONObject = lock.withLock { migrateFavorites(); savedItemsLocked() }

    /** A saved item owns optional reminders. Turning reminders off retains membership. */
    suspend fun setSavedItem(key: String, saved: Boolean, alert: JSONObject? = null): JSONObject = lock.withLock {
        migrateFavorites()
        require(saved || alert == null) { "Cannot enable an alert while removing a favorite" }
        val options = source.offers().filter { it.favoriteId == key }
        require(!saved || options.isNotEmpty() || key in source.savedKeys()) { "Item unavailable" }
        if (alert != null && alert.optBoolean("enabled", true)) {
            require(options.any { it.id == alert.optString("offer_id") }) { "Alert must belong to this favorite" }
            val created = subscribeLocked(alert)
            val spec = created.getJSONObject("spec")
            rows().filter { row ->
                val other = row.getJSONObject("spec")
                row.getString("subscription_id") != created.getString("subscription_id") &&
                    listOf("offer_id", "start_date", "end_date", "quantity", "guests").all { other.optString(it) == spec.optString(it) }
            }.forEach { cancelLocked(it.getString("subscription_id")) }
        } else {
            if (!saved || alert != null) {
                rows().filter { it.optString("favorite_id") == key || options.any { o -> o.id == it.getJSONObject("spec").optString("offer_id") } }
                    .forEach { cancelLocked(it.getString("subscription_id")) }
            }
            source.setSaved(key, saved)
        }
        changed()
        JSONObject().put("favorite_id", key).put("saved", saved).put("items", savedItemsLocked().getJSONArray("items"))
    }

    suspend fun subscribe(input: JSONObject): JSONObject = lock.withLock {
        migrateFavorites(); subscribeLocked(input)
    }
    private suspend fun subscribeLocked(input: JSONObject): JSONObject {
        val offer = source.offers().firstOrNull { it.id == input.getString("offer_id") }
            ?: throw IllegalArgumentException("Offer does not exist; use searchAlertOffers")
        val mode = input.getString("mode")
        require(mode in AlertPolicy.modes) { "mode must be any_change, below_price or at_or_below_price" }
        val quantity = input.optLong("quantity", 1); require(quantity in 1L..20L) { "quantity must be 1..20" }
        val guests = input.optLong("guests", 1); require(guests in 1L..40L) { "guests must be 1..40" }
        val maximum = if (mode == "any_change") null else input.getLong("maximum_price_minor").also { require(it > 0) }
        require(input.getString("currency") == offer.currency) { "currency must match offer" }
        val spec = JSONObject().put("offer_id", offer.id).put("start_date", input.optString("start_date", offer.startDate))
            .put("end_date", input.optString("end_date")).put("quantity", quantity).put("guests", guests)
            .put("mode", mode).put("maximum_price_minor", maximum ?: JSONObject.NULL).put("currency", offer.currency)
        val id = MessageDigest.getInstance("SHA-256").digest(spec.toString().toByteArray()).joinToString("") { "%02x".format(it) }.take(32)
        rows().firstOrNull { it.getString("subscription_id") == id }?.let {
            source.setSaved(offer.favoriteId, true); changed()
            return it.put("notification_status", notificationStatus())
        }
        require(source.kind != "flight" || spec.getString("start_date") == offer.startDate) { "Departure date must match selected flight" }
        require(rows().size < 100) { "At most 100 active alerts per App" }
        val snapshot = source.snapshot(spec) // validate exact dates and variant before persisting
        val row = JSONObject().put("subscription_id", id).put("favorite_id", offer.favoriteId).put("title", offer.title).put("spec", spec)
            .put("snapshot", snapshotJson(snapshot)).put("notification_status", notificationStatus())
        source.setSaved(offer.favoriteId, true)
        write(row)
        changed()
        if (AlertPolicy.shouldNotify(mode, maximum, null, snapshot)) notify(row, snapshot)
        return row
    }

    suspend fun list(): JSONObject = lock.withLock {
        migrateFavorites()
        JSONObject().put("items", JSONArray(rows().map { it.put("notification_status", notificationStatus()) }))
    }
    suspend fun cancel(id: String): JSONObject = lock.withLock {
        cancelLocked(id)
    }
    private fun cancelLocked(id: String): JSONObject {
        db.use { it.delete("alerts", "id=?", arrayOf(id)) }
        context.getSystemService(NotificationManager::class.java).cancel(id, 1)
        changed()
        return JSONObject().put("subscription_id", id).put("cancelled", true)
    }
    suspend fun reset() = lock.withLock {
        rows().forEach { context.getSystemService(NotificationManager::class.java).cancel(it.getString("subscription_id"), 1) }
        db.use { it.delete("alerts", null, null) }
        source.clearSaved(); changed(); Unit
    }
    /** Called by ordinary App catalogue update paths, also while UI is closed. */
    suspend fun evaluate() = lock.withLock {
        for (row in rows()) {
            try {
            val spec = row.getJSONObject("spec")
            val after = source.snapshot(spec)
            val before = readSnapshot(row.getJSONObject("snapshot"))
            val max = if (spec.isNull("maximum_price_minor")) null else spec.getLong("maximum_price_minor")
            if (AlertPolicy.shouldNotify(spec.getString("mode"), max, before, after)) notify(row, after)
            row.put("snapshot", snapshotJson(after)); row.remove("evaluation_error"); write(row)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // One unavailable source must not block the remaining subscriptions.
                row.put("evaluation_error", failure.message ?: failure.javaClass.simpleName)
                write(row)
                Log.e("PriceAlerts", "Could not evaluate ${row.optString("subscription_id")}", failure)
            }
        }
        changed()
    }
    private fun notificationStatus(): String {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) return "permission_required"
        if (manager.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) return "channel_disabled"
        return "enabled"
    }
    private fun notify(row: JSONObject, value: OfferSnapshot) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Price and availability alerts", NotificationManager.IMPORTANCE_DEFAULT))
        if (notificationStatus() != "enabled") return
        val id = row.getString("subscription_id")
        val intent = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        intent.data = Uri.parse("price-alert://${context.packageName}/$id")
        intent.putExtra("price_alert_spec", row.getJSONObject("spec").toString())
        val pending = PendingIntent.getActivity(context, id.hashCode(), intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val spec = row.getJSONObject("spec")
        val price = value.priceMinor?.let { java.math.BigDecimal.valueOf(it, 2).toPlainString() } ?: "unavailable"
        val message = "${row.getString("title")} · ${spec.optString("start_date")} ${spec.optString("end_date")} · ${spec.getString("currency")} $price · ${if (value.available) "Available" else "Unavailable"} · ${value.detail}"
        manager.notify(id, 1, Notification.Builder(context, CHANNEL).setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Price and availability update").setContentText(message)
            .setStyle(Notification.BigTextStyle().bigText(message)).setContentIntent(pending).setAutoCancel(true).build())
    }
    suspend fun execute(name: String, args: GenericDocument): JSONObject = when(name) {
        "searchAlertOffers" -> offers(args.getPropertyString("query").orEmpty())
        "listPriceAlerts" -> list()
        "listSavedItems" -> savedItems()
        "setSavedItem" -> setSavedItem(requireNotNull(args.getPropertyString("favorite_id")), args.getPropertyBoolean("saved"),
            args.getPropertyString("alert_spec_json")?.takeIf { it.isNotBlank() }?.let(::JSONObject))
        "cancelPriceAlert" -> cancel(requireNotNull(args.getPropertyString("subscription_id")))
        "subscribePriceAlert" -> {
            val input = JSONObject()
            for (key in listOf("offer_id", "start_date", "end_date", "currency", "mode"))
                args.getPropertyString(key)?.let { input.put(key, it) }
            for (key in listOf("quantity", "guests", "maximum_price_minor"))
                if (key in args.propertyNames) input.put(key, args.getPropertyLong(key))
            subscribe(input)
        }
        else -> throw IllegalArgumentException("Unknown price alert function")
    }
    private class Store(context: Context, name: String): SQLiteOpenHelper(context, name, null, 1) {
        override fun onCreate(db: SQLiteDatabase) { db.execSQL("CREATE TABLE alerts(id TEXT PRIMARY KEY, body TEXT NOT NULL)") }
        override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) { error("Unsupported alert schema migration") }
    }
    companion object {
        private val lock = Mutex()
        val revision = kotlinx.coroutines.flow.MutableStateFlow(0L)
        private fun changed() { revision.value += 1L }
        const val CHANNEL = "price_alerts"
        val functions = setOf("searchAlertOffers", "subscribePriceAlert", "listPriceAlerts", "cancelPriceAlert", "listSavedItems", "setSavedItem")
    }
}
