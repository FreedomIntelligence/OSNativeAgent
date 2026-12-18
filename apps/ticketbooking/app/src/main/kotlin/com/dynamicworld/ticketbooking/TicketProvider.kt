package com.dynamicworld.ticketbooking

import android.content.ContentProvider
import android.content.ContentValues
import android.content.UriMatcher
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Binder
import android.os.Process
import android.os.Bundle
import android.util.Base64
import com.dynamicworld.ticketbooking.database.TicketDatabase
import com.dynamicworld.ticketbooking.domain.TicketDomainService
import org.json.JSONArray
import org.json.JSONObject

/**
 * Canonical evaluator readback invoked by the host over ADB. It is benchmark
 * instrumentation and is not registered as a model-visible App database tool.
 */
class TicketProvider : ContentProvider() {

    /** Authenticate on the Binder thread, before any coroutine changes caller identity. */
    private fun authorizeWorldCaller() {
        val uid = Binder.getCallingUid()
        if (uid != 0 && uid != 2000 && uid != Process.myUid()) {
            throw SecurityException("world control requires shell or app UID")
        }
    }

    companion object {
        const val AUTHORITY = "com.dynamicworld.ticketbooking.provider"
        private const val TRIPS = 1
        private const val SEARCH = 2
        private const val ORDERS = 3
        private const val AUDIT = 4
        private const val STATE = 5
        private const val PROFILES = 6
        private const val DISRUPTIONS = 7
        private const val ORDER_TRAVELERS = 8
        private val SNAPSHOT_QUERIES = listOf(
            "trips" to """
                SELECT trip_id, mode, carrier, origin, destination, depart_ts, arrive_ts,
                       duration_min, cabin_class, price, stops, seats_left, service_status,
                       delay_min, terminal, arrival_terminal, fare_brand, baggage_policy,
                       change_policy, refund_policy, status_reason, resource_version,
                       last_updated_at, fare_options_json
                FROM trips
            """.trimIndent(),
            "orders" to """
                SELECT order_id, trip_id, mode, carrier, origin, destination, depart_ts,
                       cabin_class, price, unit_price, traveler_count, passenger,
                       seat_preference, status, document_type, document_last4, contact_email,
                       baggage_selection, fare_policy_acknowledged, quote_resource_version,
                       fare_brand_snapshot, baggage_policy_snapshot, change_policy_snapshot,
                       refund_policy_snapshot, order_handle, checkout_id, payment_id,
                       payment_receipt_id, payment_result_version,
                       payment_result_idempotency_key,
                       CAST(settled_amount AS REAL) AS settled_amount, created_at,
                       journey_status, updated_at, fare_quote_json, document_number
                FROM ticket_orders ORDER BY created_at DESC
            """.trimIndent(),
            "audit" to """
                SELECT event_type, details, timestamp FROM audit_events ORDER BY id DESC
            """.trimIndent(),
            "state" to "SELECT `key`, value FROM app_runtime_state",
            "profiles" to """
                SELECT traveler_id, name, document_type, document_last4, contact_email,
                       seat_preference, baggage_preference, loyalty_label, updated_at, document_number
                FROM traveler_profiles ORDER BY updated_at DESC
            """.trimIndent(),
            "disruptions" to """
                SELECT case_id, order_id, original_trip_id, reason,
                       original_resource_version, status, selected_trip_id, opened_at,
                       updated_at
                FROM disruption_cases ORDER BY opened_at DESC
            """.trimIndent(),
            "order_travelers" to """
                SELECT traveler_snapshot_id, order_id, position, profile_id, name,
                       document_type, document_last4, seat_preference, baggage_selection,
                       loyalty_label, created_at, document_number
                FROM order_travelers ORDER BY order_id, position
            """.trimIndent(),
        )
        private val uriMatcher = UriMatcher(UriMatcher.NO_MATCH).apply {
            addURI(AUTHORITY, "trips", TRIPS)
            addURI(AUTHORITY, "search", SEARCH)
            addURI(AUTHORITY, "orders", ORDERS)
            addURI(AUTHORITY, "audit", AUDIT)
            addURI(AUTHORITY, "state", STATE)
            addURI(AUTHORITY, "profiles", PROFILES)
            addURI(AUTHORITY, "disruptions", DISRUPTIONS)
            addURI(AUTHORITY, "order_travelers", ORDER_TRAVELERS)
        }
    }

    private lateinit var db: TicketDatabase

    override fun onCreate(): Boolean {
        db = TicketDatabase.getDatabase(context!!)
        return true
    }

    override fun query(
        uri: Uri, projection: Array<String>?, selection: String?,
        selectionArgs: Array<String>?, sortOrder: String?
    ): Cursor? {
        authorizeWorldCaller()
        return queryWorld(uri, projection, selection, selectionArgs, sortOrder)
    }

    private fun queryWorld(
        uri: Uri, projection: Array<String>?, selection: String?,
        selectionArgs: Array<String>?, sortOrder: String?
    ): Cursor? {
        val match = uriMatcher.match(uri)
        val resetFence = db.appRuntimeStateDao().get(TicketDomainService.RESET_IN_PROGRESS_KEY)
        if (resetFence != null) {
            return if (match == STATE) {
                MatrixCursor(arrayOf("key", "value")).apply {
                    addRow(arrayOf(TicketDomainService.RESET_IN_PROGRESS_KEY, resetFence.value))
                }
            } else {
                null
            }
        }
        return when (match) {
            TRIPS -> tripCursor(db.tripDao().getAll())
            SEARCH -> querySearch(uri)
            ORDERS -> queryOrders()
            AUDIT -> queryAudit()
            STATE -> queryState()
            PROFILES -> queryProfiles()
            DISRUPTIONS -> queryDisruptions()
            ORDER_TRAVELERS -> queryOrderTravelers()
            else -> null
        }
    }

    private val tripCols = arrayOf("trip_id", "mode", "carrier", "origin", "destination",
        "depart_ts", "depart_date", "arrive_ts", "duration_min", "cabin_class", "price", "stops", "seats_left",
        "service_status", "delay_min", "terminal", "arrival_terminal", "fare_brand", "baggage_policy", "change_policy", "refund_policy", "status_reason", "resource_version", "last_updated_at", "fare_options_json")

    private fun tripCursor(trips: List<com.dynamicworld.ticketbooking.database.entities.Trip>): Cursor {
        val c = MatrixCursor(tripCols)
        for (t in trips) c.addRow(arrayOf(
            t.trip_id, t.mode, t.carrier, t.origin, t.destination,
            t.depart_ts, formatDepartDate(t.depart_ts), t.arrive_ts, t.duration_min, t.cabin_class, t.price, t.stops, t.seats_left,
            t.service_status, t.delay_min, t.terminal, t.arrival_terminal, t.fare_brand, t.baggage_policy,
            t.change_policy, t.refund_policy, t.status_reason, t.resource_version, t.last_updated_at, t.fare_options_json))
        return c
    }

    private fun querySearch(uri: Uri): Cursor {
        val mode = uri.getQueryParameter("mode") ?: ""
        val origin = uri.getQueryParameter("origin") ?: ""
        val destination = uri.getQueryParameter("destination") ?: ""
        val sort = uri.getQueryParameter("sort") ?: ""
        val maxPrice = uri.getQueryParameter("max_price")?.toDoubleOrNull() ?: 0.0
        val cabin = uri.getQueryParameter("cabin_class") ?: ""
        val directOnly = if (uri.getQueryParameter("direct_only")?.lowercase() in listOf("1", "true", "yes")) 1 else 0
        val range = departDateRange(
            uri.getQueryParameter("year")?.toIntOrNull(),
            uri.getQueryParameter("month")?.toIntOrNull(),
            uri.getQueryParameter("day")?.toIntOrNull()
        )
        return tripCursor(db.tripDao().search(
            mode,
            origin,
            destination,
            maxPrice,
            cabin,
            directOnly,
            range?.startMs ?: 0L,
            range?.endMs ?: 0L,
            sort
        ))
    }

    private fun queryOrders(): Cursor {
        val c = MatrixCursor(arrayOf("order_id", "trip_id", "mode", "carrier", "origin",
            "destination", "depart_ts", "cabin_class", "price", "unit_price", "traveler_count", "passenger", "seat_preference", "status",
            "document_type", "document_last4", "contact_email", "baggage_selection", "fare_policy_acknowledged",
            "quote_resource_version", "fare_brand_snapshot", "baggage_policy_snapshot", "change_policy_snapshot",
            "refund_policy_snapshot", "order_handle", "checkout_id", "payment_id", "payment_receipt_id",
            "payment_result_version", "payment_result_idempotency_key", "settled_amount",
            "created_at", "journey_status", "updated_at", "fare_quote_json", "document_number"))
        for (o in db.ticketOrderDao().getAll()) c.addRow(arrayOf(
            o.order_id, o.trip_id, o.mode, o.carrier, o.origin, o.destination, o.depart_ts,
            o.cabin_class, o.price, o.unit_price, o.traveler_count, o.passenger, o.seat_preference, o.status, o.document_type, o.document_last4,
            o.contact_email, o.baggage_selection, if (o.fare_policy_acknowledged) 1 else 0, o.quote_resource_version,
            o.fare_brand_snapshot, o.baggage_policy_snapshot, o.change_policy_snapshot, o.refund_policy_snapshot,
            o.order_handle, o.checkout_id, o.payment_id, o.payment_receipt_id,
            o.payment_result_version, o.payment_result_idempotency_key, o.settled_amount, o.created_at,
            o.journey_status, o.updated_at, o.fare_quote_json, o.document_number))
        return c
    }

    private fun queryAudit(): Cursor {
        val c = MatrixCursor(arrayOf("event_type", "details", "timestamp"))
        for (a in db.auditEventDao().getAll()) c.addRow(arrayOf(a.event_type, a.details, a.timestamp))
        return c
    }

    private fun queryState(): Cursor {
        val c = MatrixCursor(arrayOf("key", "value"))
        for (s in db.appRuntimeStateDao().getAll()) c.addRow(arrayOf(s.key, s.value))
        return c
    }

    private fun queryProfiles(): Cursor {
        val c = MatrixCursor(arrayOf("traveler_id", "name", "document_type", "document_last4", "contact_email", "seat_preference", "baggage_preference", "loyalty_label", "updated_at", "document_number"))
        for (p in db.travelerProfileDao().getAll()) c.addRow(arrayOf(p.traveler_id, p.name, p.document_type, p.document_last4, p.contact_email, p.seat_preference, p.baggage_preference, p.loyalty_label, p.updated_at, p.document_number))
        return c
    }

    private fun queryDisruptions(): Cursor {
        val c = MatrixCursor(arrayOf("case_id", "order_id", "original_trip_id", "reason", "original_resource_version", "status", "selected_trip_id", "opened_at", "updated_at"))
        for (d in db.disruptionCaseDao().getAll()) c.addRow(arrayOf(d.case_id, d.order_id, d.original_trip_id, d.reason, d.original_resource_version, d.status, d.selected_trip_id, d.opened_at, d.updated_at))
        return c
    }

    private fun queryOrderTravelers(): Cursor {
        val c = MatrixCursor(arrayOf("traveler_snapshot_id", "order_id", "position", "profile_id", "name", "document_type", "document_last4", "seat_preference", "baggage_selection", "loyalty_label", "created_at", "document_number"))
        for (t in db.orderTravelerDao().getAll()) c.addRow(arrayOf(t.traveler_snapshot_id, t.order_id, t.position, t.profile_id, t.name, t.document_type, t.document_last4, t.seat_preference, t.baggage_selection, t.loyalty_label, t.created_at, t.document_number))
        return c
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        authorizeWorldCaller()
        return callWorld(method, arg, extras)
    }

    private fun callWorld(method: String, arg: String?, extras: Bundle?): Bundle {
        val result = try {
            when (method) {
                "ticket_snapshot_v1" -> {
                    val (episodeId, snapshot) = buildSnapshotJson()
                    val payload = snapshot.toString().toByteArray(Charsets.UTF_8)
                    Bundle().apply {
                        putBoolean("ok", true)
                        putInt("schema_version", 1)
                        putString("consistency_class", "room_atomic")
                        putString("episode_id", episodeId)
                        putString("snapshot_b64", Base64.encodeToString(payload, Base64.NO_WRAP))
                    }
                }
                else -> failure("unknown_method")
            }
        } catch (e: Exception) {
            failure(e.message ?: e.javaClass.simpleName)
        }
        return result.withJsonEnvelope()
    }

    private fun buildSnapshotJson(): Pair<String, JSONObject> =
        db.runInTransaction<Pair<String, JSONObject>> {
            check(db.appRuntimeStateDao().get(TicketDomainService.RESET_IN_PROGRESS_KEY) == null) {
                "reset_in_progress"
            }
            val episodeId = db.appRuntimeStateDao().get("episode_id")?.value.orEmpty()
            check(episodeId.isNotBlank()) { "not_initialized" }
            val snapshot = JSONObject().apply {
                SNAPSHOT_QUERIES.forEach { (surface, sql) ->
                    val rows = readRows(sql)
                    if (surface == "trips") {
                        for (index in 0 until rows.length()) {
                            val row = rows.getJSONObject(index)
                            row.put("depart_date", formatDepartDate(row.getLong("depart_ts")))
                        }
                    }
                    put(surface, rows)
                }
            }
            episodeId to snapshot
        }

    private fun readRows(sql: String): JSONArray {
        val rows = JSONArray()
        db.openHelper.readableDatabase.query(sql).use { cursor ->
            while (cursor.moveToNext()) {
                val row = JSONObject()
                cursor.columnNames.forEachIndexed { index, column ->
                    val value: Any = when (cursor.getType(index)) {
                        Cursor.FIELD_TYPE_NULL -> JSONObject.NULL
                        Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(index)
                        Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(index)
                        Cursor.FIELD_TYPE_BLOB -> Base64.encodeToString(
                            cursor.getBlob(index), Base64.NO_WRAP,
                        )
                        else -> cursor.getString(index)
                    }
                    row.put(column, value)
                }
                rows.put(row)
            }
        }
        return rows
    }

    private fun failure(error: String): Bundle = Bundle().apply {
        putBoolean("ok", false)
        putString("error", error)
    }

    private fun Bundle.withJsonEnvelope(): Bundle = apply {
        val envelope = JSONObject()
        keySet().filter { it != "result_json" }.sorted().forEach { key ->
            envelope.put(key, get(key) ?: JSONObject.NULL)
        }
        clear()
        putString("result_json", envelope.toString())
    }

    override fun getType(uri: Uri): String = "vnd.android.cursor.dir/vnd.$AUTHORITY.item"
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<String>?): Int = 0
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int = 0
}
