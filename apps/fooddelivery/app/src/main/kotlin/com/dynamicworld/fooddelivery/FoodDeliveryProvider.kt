package com.dynamicworld.fooddelivery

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
import androidx.room.withTransaction
import com.dynamicworld.fooddelivery.data.FoodAddressStore
import com.dynamicworld.fooddelivery.database.FoodDeliveryDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Host-evaluator/verifier readback. This provider is deliberately not
 * registered in the model-visible tool registry and exposes no mutation call.
 */
class FoodDeliveryProvider : ContentProvider() {

    /** Authenticate on the Binder thread, before any coroutine changes caller identity. */
    private fun authorizeWorldCaller() {
        val uid = Binder.getCallingUid()
        if (uid != 0 && uid != 2000 && uid != Process.myUid()) {
            throw SecurityException("world control requires shell or app UID")
        }
    }

    private lateinit var database: FoodDeliveryDatabase

    override fun onCreate(): Boolean {
        val appContext = context?.applicationContext ?: return false
        database = FoodDeliveryDatabase.getDatabase(appContext)
        return true
    }

    override fun query(
        uri: Uri,
        projection: Array<String>?,
        selection: String?,
        selectionArgs: Array<String>?,
        sortOrder: String?,
    ): Cursor? {
        authorizeWorldCaller()
        return queryWorld(uri, projection, selection, selectionArgs, sortOrder)
    }

    private fun queryWorld(
        uri: Uri,
        projection: Array<String>?,
        selection: String?,
        selectionArgs: Array<String>?,
        sortOrder: String?,
    ): Cursor? = runBlocking(Dispatchers.IO) {
        when (matcher.match(uri)) {
            RESTAURANTS -> MatrixCursor(RESTAURANT_COLUMNS).apply {
                database.restaurantDao().getAll().forEach { restaurant ->
                    addRow(arrayOf(
                        restaurant.restaurant_id,
                        restaurant.name,
                        restaurant.cuisine_type,
                        restaurant.service_area,
                        restaurant.rating,
                        restaurant.delivery_time_min,
                        restaurant.delivery_fee,
                        restaurant.min_order,
                        if (restaurant.is_open) 1 else 0,
                        restaurant.image_role,
                        restaurant.delivery_window_start_at,
                        restaurant.delivery_window_end_at,
                        restaurant.order_cutoff_at,
                    ))
                }
            }
            ORDERS -> MatrixCursor(ORDER_COLUMNS).apply {
                database.orderDao().getAll().forEach { order ->
                    addRow(arrayOf(
                        order.order_id,
                        order.order_handle,
                        order.restaurant_id,
                        order.status,
                        order.status_reason,
                        order.subtotal,
                        order.delivery_fee,
                        order.tax,
                        order.tip,
                        order.total,
                        order.delivery_address,
                        sha256(order.phone_number),
                        order.delivery_instructions,
                        order.tracking_url,
                        order.checkout_id,
                        order.payment_id,
                        order.payment_receipt_id,
                        order.payment_result_version,
                        order.payment_result_idempotency_key,
                        order.settled_amount,
                        if (order.inventory_reserved) 1 else 0,
                        order.resource_version,
                        order.next_transition_at,
                        order.estimated_delivery_start_at,
                        order.estimated_delivery_end_at,
                        order.confirmed_at,
                        order.preparing_at,
                        order.out_for_delivery_at,
                        order.delivered_at,
                        order.cancelled_at,
                        order.created_at,
                        order.updated_at,
                    ))
                }
            }
            ORDER_ITEMS -> MatrixCursor(ORDER_ITEM_COLUMNS).apply {
                database.orderItemDao().getAll().forEach { item ->
                    addRow(arrayOf(
                        item.item_id,
                        item.order_id,
                        item.menu_item_id,
                        item.quantity,
                        item.unit_price,
                        item.special_instructions,
                    ))
                }
            }
            RATINGS -> MatrixCursor(RATING_COLUMNS).apply {
                database.foodRatingDao().getAll().forEach { row ->
                    addRow(arrayOf(row.rating_id, row.order_id, row.restaurant_id, row.stars, row.comment, row.created_at, row.updated_at))
                }
            }
            MERCHANT_REVIEWS -> MatrixCursor(MERCHANT_REVIEW_COLUMNS).apply {
                database.merchantReviewDao().getAll().forEach { row ->
                    addRow(arrayOf(
                        row.review_id,
                        row.restaurant_id,
                        row.author_name,
                        row.stars,
                        row.comment,
                        if (row.verified_order) 1 else 0,
                        row.created_at,
                        row.updated_at,
                        row.resource_version,
                    ))
                }
            }
            COURIERS -> MatrixCursor(COURIER_COLUMNS).apply {
                database.deliveryCourierDao().getAll().forEach { row ->
                    addRow(arrayOf(
                        row.courier_id,
                        row.display_name,
                        row.vehicle_type,
                        row.rating,
                        row.completed_deliveries,
                        row.avatar_key,
                        if (row.fictional_profile) 1 else 0,
                        row.resource_version,
                        row.updated_at,
                    ))
                }
            }
            DELIVERY_ASSIGNMENTS -> MatrixCursor(DELIVERY_ASSIGNMENT_COLUMNS).apply {
                database.deliveryAssignmentDao().getAll().forEach { row ->
                    addRow(arrayOf(
                        row.assignment_id,
                        row.order_id,
                        row.courier_id,
                        row.route_id,
                        row.status,
                        row.assigned_at,
                        row.picked_up_at,
                        row.completed_at,
                        row.resource_version,
                        row.updated_at,
                    ))
                }
            }
            DELIVERY_ROUTES -> MatrixCursor(DELIVERY_ROUTE_COLUMNS).apply {
                database.deliveryRouteDao().getAll().forEach { row ->
                    addRow(arrayOf(
                        row.route_id,
                        row.assignment_id,
                        row.origin_label,
                        row.destination_label,
                        row.distance_m,
                        row.planned_duration_s,
                        row.traffic_level,
                        row.eta_at,
                        row.current_sample_sequence,
                        row.current_progress,
                        row.current_latitude,
                        row.current_longitude,
                        row.resource_version,
                        row.updated_at,
                    ))
                }
            }
            LOCATION_SAMPLES -> MatrixCursor(LOCATION_SAMPLE_COLUMNS).apply {
                val routeId = uri.getQueryParameter("route_id")
                val rows = if (routeId.isNullOrBlank()) {
                    database.deliveryLocationSampleDao().getAll()
                } else {
                    database.deliveryLocationSampleDao().getForRoute(routeId)
                }
                rows.forEach { row ->
                    addRow(arrayOf(
                        row.sample_id,
                        row.route_id,
                        row.sequence,
                        row.latitude,
                        row.longitude,
                        row.progress,
                        row.speed_mps,
                        row.traffic_level,
                        row.eta_at,
                        row.recorded_at,
                        row.source,
                        row.resource_version,
                    ))
                }
            }
            SAVED_ADDRESSES -> MatrixCursor(SAVED_ADDRESS_COLUMNS).apply {
                FoodAddressStore(requireNotNull(context).applicationContext).list().forEach { row ->
                    addRow(arrayOf(row.id, row.label, row.address, row.notes))
                }
            }
            SUPPORT -> MatrixCursor(SUPPORT_COLUMNS).apply {
                database.foodSupportRequestDao().getAll().forEach { row ->
                    addRow(arrayOf(row.support_id, row.order_id, row.topic, row.message, row.status, row.created_at, row.updated_at))
                }
            }
            REORDER_DRAFTS -> MatrixCursor(REORDER_DRAFT_COLUMNS).apply {
                database.foodReorderDraftDao().getAll().forEach { row ->
                    addRow(arrayOf(row.draft_id, row.source_order_id, row.restaurant_id, row.delivery_address, row.status, row.conflict_summary, row.current_subtotal, row.created_at, row.updated_at))
                }
            }
            REORDER_ITEMS -> MatrixCursor(REORDER_ITEM_COLUMNS).apply {
                database.foodReorderDraftItemDao().getAll().forEach { row ->
                    addRow(arrayOf(row.draft_item_id, row.draft_id, row.menu_item_id, row.quantity, row.original_unit_price, row.current_unit_price, row.special_instructions, row.availability))
                }
            }
            MENU -> MatrixCursor(MENU_COLUMNS).apply {
                database.menuItemDao().getAll().forEach { item ->
                    addRow(arrayOf(
                        item.item_id,
                        item.restaurant_id,
                        item.name,
                        item.description,
                        item.price,
                        item.category,
                        item.stock_count,
                        if (item.is_available) 1 else 0,
                        item.resource_version,
                        item.updated_at,
                        item.image_role,
                    ))
                }
            }
            OPERATIONS -> MatrixCursor(OPERATION_COLUMNS).apply {
                val limit = uri.getQueryParameter("limit")?.toIntOrNull()?.coerceIn(1, 500) ?: 100
                database.foodOperationDao().list(limit).forEach { row ->
                    addRow(arrayOf(
                        row.operation_id,
                        row.operation_type,
                        row.object_handle,
                        row.status,
                        row.before_version,
                        row.after_version,
                        row.receipt_json,
                        row.timestamp,
                    ))
                }
            }
            AUDIT -> MatrixCursor(AUDIT_COLUMNS).apply {
                database.auditEventDao().getRecent().forEach { row ->
                    addRow(arrayOf(
                        row.audit_id,
                        row.event_type,
                        row.operation_id,
                        row.object_handle,
                        row.actor,
                        row.before_version,
                        row.after_version,
                        row.details,
                        row.timestamp,
                    ))
                }
            }
            STATE -> MatrixCursor(STATE_COLUMNS).apply {
                val keys = listOf(
                    "task_id",
                    "episode_id",
                    "logical_time_ms",
                    "logical_clock_mode",
                    "reset_completed_at",
                    "last_sync_at",
                )
                keys.mapNotNull { database.appRuntimeStateDao().get(it) }.forEach { row ->
                    addRow(arrayOf(row.key, row.value, row.updated_at))
                }
                // Event ledger lookup is explicit to avoid exposing unrelated private state.
                uri.getQueryParameter("event_id")?.trim()?.takeIf { it.isNotEmpty() }?.let { eventId ->
                    database.appRuntimeStateDao().get("world_event:$eventId")?.let { row ->
                        addRow(arrayOf(row.key, row.value, row.updated_at))
                    }
                }
            }
            OUTBOX -> MatrixCursor(OUTBOX_COLUMNS).apply {
                val operationId = uri.getQueryParameter("operation_id")
                val rows = if (operationId.isNullOrBlank()) {
                    database.foodOutboxDao().pending()
                } else {
                    listOfNotNull(database.foodOutboxDao().get(operationId))
                }
                rows.forEach { row ->
                    addRow(arrayOf(
                        row.operation_id,
                        row.effect_type,
                        row.object_handle,
                        row.status,
                        row.attempts,
                        row.last_error,
                        row.created_at,
                        row.delivered_at,
                    ))
                }
            }
            else -> null
        }
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        authorizeWorldCaller()
        return callWorld(method, arg, extras)
    }

    private fun callWorld(method: String, arg: String?, extras: Bundle?): Bundle =
        runBlocking(Dispatchers.IO) {
            val result = when (method) {
                "food_reset_status" -> {
                    val episode = database.appRuntimeStateDao().get("episode_id")
                    val task = database.appRuntimeStateDao().get("task_id")
                    val completed = database.appRuntimeStateDao().get("reset_completed_at")
                    Bundle().apply {
                        putBoolean("ok", episode != null && completed != null)
                        putString("episode_id", episode?.value.orEmpty())
                        putString("task_id", task?.value.orEmpty())
                        putLong("reset_completed_at", completed?.value?.toLongOrNull() ?: 0L)
                        if (episode == null || completed == null) putString("error", "not_initialized")
                    }
                }
                "food_world_event_status" -> {
                    val eventId = extras?.getString("event_id") ?: arg.orEmpty()
                    val ledger = database.appRuntimeStateDao().get("world_event:${eventId.trim()}")
                    val operation = database.foodOperationDao().get("world_${eventId.trim()}")
                    Bundle().apply {
                        putBoolean("ok", ledger != null && operation?.status == "succeeded")
                        putString("event_id", eventId)
                        putString("operation_status", operation?.status.orEmpty())
                        putString("receipt_json", operation?.receipt_json.orEmpty())
                        putLong("applied_at", ledger?.value?.toLongOrNull() ?: 0L)
                        if (operation == null) putString("error", "not_found")
                    }
                }
                "food_outbox_status" -> {
                    val operationId = extras?.getString("operation_id") ?: arg.orEmpty()
                    val row = database.foodOutboxDao().get(operationId)
                    Bundle().apply {
                        putBoolean("ok", row != null)
                        putString("operation_id", operationId)
                        putString("delivery_status", row?.status.orEmpty())
                        putInt("attempts", row?.attempts ?: 0)
                        putString("last_error", row?.last_error.orEmpty())
                        putLong("delivered_at", row?.delivered_at ?: 0L)
                        if (row == null) putString("error", "not_found")
                    }
                }
                "food_snapshot_v1" -> {
                    val payload = buildSnapshotJson(includeOrderItems = false).toString().toByteArray(Charsets.UTF_8)
                    Bundle().apply {
                        putBoolean("ok", true)
                        putInt("schema_version", 1)
                        putString("snapshot_b64", Base64.encodeToString(payload, Base64.NO_WRAP))
                    }
                }
                "food_snapshot_v2" -> {
                    val payload = buildSnapshotJson(includeOrderItems = true).toString().toByteArray(Charsets.UTF_8)
                    Bundle().apply {
                        putBoolean("ok", true)
                        putInt("schema_version", 2)
                        putString("snapshot_b64", Base64.encodeToString(payload, Base64.NO_WRAP))
                    }
                }
                "food_snapshot_v3" -> {
                    val payload = buildSnapshotJson(
                        includeOrderItems = true,
                        includeSavedAddresses = true,
                    ).toString().toByteArray(Charsets.UTF_8)
                    Bundle().apply {
                        putBoolean("ok", true)
                        putInt("schema_version", 3)
                        putString("snapshot_b64", Base64.encodeToString(payload, Base64.NO_WRAP))
                    }
                }
                else -> Bundle().apply {
                    putBoolean("ok", false)
                    putString("error", "unknown_method")
                }
            }
            result.withJsonEnvelope()
        }

    private suspend fun buildSnapshotJson(
        includeOrderItems: Boolean,
        includeSavedAddresses: Boolean = false,
    ): JSONObject = database.withTransaction {
        JSONObject().apply {
            SNAPSHOT_TABLES.forEach { (surface, table, orderBy) ->
                if (!includeOrderItems && surface == "order_items") return@forEach
                put(
                    surface,
                    readTable(
                        table,
                        orderBy,
                        projection = if (surface == "orders") {
                            ORDER_COLUMNS.joinToString(", ") { column ->
                                if (column == "phone_number_sha256") {
                                    "phone_number AS phone_number_sha256"
                                } else {
                                    column
                                }
                            }
                        } else {
                            "*"
                        },
                        sha256Columns = if (surface == "orders") {
                            setOf("phone_number_sha256")
                        } else {
                            emptySet()
                        },
                    ),
                )
            }
            if (includeSavedAddresses) {
                val addresses = JSONArray()
                FoodAddressStore(requireNotNull(context).applicationContext).list().forEach { row ->
                    addresses.put(
                        JSONObject()
                            .put("id", row.id)
                            .put("label", row.label)
                            .put("address", row.address)
                            .put("notes", row.notes),
                    )
                }
                put("saved_addresses", addresses)
            }
        }
    }

    private fun readTable(
        table: String,
        orderBy: String,
        projection: String = "*",
        sha256Columns: Set<String> = emptySet(),
    ): JSONArray {
        val rows = JSONArray()
        database.openHelper.readableDatabase
            .query("SELECT $projection FROM `$table` ORDER BY $orderBy")
            .use { cursor ->
                while (cursor.moveToNext()) {
                    val row = JSONObject()
                    cursor.columnNames.forEachIndexed { index, column ->
                        val value: Any = if (column in sha256Columns && !cursor.isNull(index)) {
                            sha256(cursor.getString(index))
                        } else when (cursor.getType(index)) {
                            Cursor.FIELD_TYPE_NULL -> JSONObject.NULL
                            Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(index)
                            Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(index)
                            Cursor.FIELD_TYPE_BLOB -> Base64.encodeToString(
                                cursor.getBlob(index),
                                Base64.NO_WRAP,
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

    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }

    private fun Bundle.withJsonEnvelope(): Bundle = apply {
        val envelope = JSONObject()
        keySet().filter { it != "result_json" }.sorted().forEach { key ->
            envelope.put(key, get(key) ?: JSONObject.NULL)
        }
        clear()
        putString("result_json", envelope.toString())
    }

    override fun getType(uri: Uri): String = "vnd.android.cursor.dir/vnd.$AUTHORITY.${uri.lastPathSegment}"
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<String>?,
    ): Int = 0
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int = 0

    companion object {
        const val AUTHORITY = "com.dynamicworld.fooddelivery.provider"
        val RESTAURANTS_URI: Uri = Uri.parse("content://$AUTHORITY/restaurants")
        val ORDERS_URI: Uri = Uri.parse("content://$AUTHORITY/orders")
        val MENU_URI: Uri = Uri.parse("content://$AUTHORITY/menu")
        val OPERATIONS_URI: Uri = Uri.parse("content://$AUTHORITY/operations")
        val AUDIT_URI: Uri = Uri.parse("content://$AUTHORITY/audit")
        val STATE_URI: Uri = Uri.parse("content://$AUTHORITY/state")
        val OUTBOX_URI: Uri = Uri.parse("content://$AUTHORITY/outbox")
        val MERCHANT_REVIEWS_URI: Uri = Uri.parse("content://$AUTHORITY/merchant_reviews")
        val COURIERS_URI: Uri = Uri.parse("content://$AUTHORITY/couriers")
        val DELIVERY_ASSIGNMENTS_URI: Uri = Uri.parse("content://$AUTHORITY/delivery_assignments")
        val DELIVERY_ROUTES_URI: Uri = Uri.parse("content://$AUTHORITY/delivery_routes")
        val LOCATION_SAMPLES_URI: Uri = Uri.parse("content://$AUTHORITY/location_samples")
        val SAVED_ADDRESSES_URI: Uri = Uri.parse("content://$AUTHORITY/saved_addresses")

        private const val ORDERS = 1
        private const val MENU = 2
        private const val OPERATIONS = 3
        private const val AUDIT = 4
        private const val STATE = 5
        private const val OUTBOX = 6
        private const val RATINGS = 7
        private const val SUPPORT = 8
        private const val REORDER_DRAFTS = 9
        private const val REORDER_ITEMS = 10
        private const val MERCHANT_REVIEWS = 11
        private const val COURIERS = 12
        private const val DELIVERY_ASSIGNMENTS = 13
        private const val DELIVERY_ROUTES = 14
        private const val LOCATION_SAMPLES = 15
        private const val RESTAURANTS = 16
        private const val ORDER_ITEMS = 17
        private const val SAVED_ADDRESSES = 18
        private val SNAPSHOT_TABLES = listOf(
            Triple("restaurants", "restaurants", "restaurant_id"),
            Triple("orders", "orders", "order_id"),
            Triple("order_items", "order_items", "order_id, item_id"),
            Triple("menu", "menu_items", "item_id"),
            Triple("audit", "audit_events", "audit_id"),
            Triple("ratings", "food_ratings", "rating_id"),
            Triple("merchant_reviews", "merchant_reviews", "review_id"),
            Triple("support", "food_support_requests", "support_id"),
            Triple("reorder_drafts", "food_reorder_drafts", "draft_id"),
            Triple("reorder_items", "food_reorder_draft_items", "draft_item_id"),
            Triple("couriers", "delivery_couriers", "courier_id"),
            Triple("delivery_assignments", "delivery_assignments", "assignment_id"),
            Triple("delivery_routes", "delivery_routes", "route_id"),
            Triple("location_samples", "delivery_location_samples", "route_id, sequence"),
            Triple("state", "app_runtime_state", "key"),
        )
        private val matcher = UriMatcher(UriMatcher.NO_MATCH).apply {
            addURI(AUTHORITY, "restaurants", RESTAURANTS)
            addURI(AUTHORITY, "orders", ORDERS)
            addURI(AUTHORITY, "order_items", ORDER_ITEMS)
            addURI(AUTHORITY, "menu", MENU)
            addURI(AUTHORITY, "operations", OPERATIONS)
            addURI(AUTHORITY, "audit", AUDIT)
            addURI(AUTHORITY, "state", STATE)
            addURI(AUTHORITY, "outbox", OUTBOX)
            addURI(AUTHORITY, "ratings", RATINGS)
            addURI(AUTHORITY, "support", SUPPORT)
            addURI(AUTHORITY, "reorder_drafts", REORDER_DRAFTS)
            addURI(AUTHORITY, "reorder_items", REORDER_ITEMS)
            addURI(AUTHORITY, "merchant_reviews", MERCHANT_REVIEWS)
            addURI(AUTHORITY, "couriers", COURIERS)
            addURI(AUTHORITY, "delivery_assignments", DELIVERY_ASSIGNMENTS)
            addURI(AUTHORITY, "delivery_routes", DELIVERY_ROUTES)
            addURI(AUTHORITY, "location_samples", LOCATION_SAMPLES)
            addURI(AUTHORITY, "saved_addresses", SAVED_ADDRESSES)
        }

        private val RESTAURANT_COLUMNS = arrayOf(
            "restaurant_id", "name", "cuisine_type", "service_area", "rating",
            "delivery_time_min", "delivery_fee", "min_order", "is_open",
            "image_role", "delivery_window_start_at", "delivery_window_end_at", "order_cutoff_at",
        )
        private val ORDER_COLUMNS = arrayOf(
            "order_id", "order_handle", "restaurant_id", "status", "status_reason",
            "subtotal", "delivery_fee", "tax", "tip", "total", "delivery_address",
            "phone_number_sha256",
            "delivery_instructions", "tracking_url", "checkout_id", "payment_id",
            "payment_receipt_id", "payment_result_version", "payment_result_idempotency_key", "settled_amount",
            "inventory_reserved", "resource_version", "next_transition_at", "estimated_delivery_start_at", "estimated_delivery_end_at", "confirmed_at",
            "preparing_at", "out_for_delivery_at", "delivered_at", "cancelled_at",
            "created_at", "updated_at",
        )
        private val ORDER_ITEM_COLUMNS = arrayOf(
            "item_id", "order_id", "menu_item_id", "quantity", "unit_price",
            "special_instructions",
        )
        private val SAVED_ADDRESS_COLUMNS = arrayOf("id", "label", "address", "notes")
        private val MENU_COLUMNS = arrayOf(
            "item_id", "restaurant_id", "name", "description", "price", "category",
            "stock_count", "is_available", "resource_version", "updated_at", "image_role",
        )
        private val OPERATION_COLUMNS = arrayOf(
            "operation_id", "operation_type", "object_handle", "status", "before_version",
            "after_version", "receipt_json", "timestamp",
        )
        private val AUDIT_COLUMNS = arrayOf(
            "audit_id", "event_type", "operation_id", "object_handle", "actor",
            "before_version", "after_version", "details", "timestamp",
        )
        private val STATE_COLUMNS = arrayOf("key", "value", "updated_at")
        private val OUTBOX_COLUMNS = arrayOf(
            "operation_id", "effect_type", "object_handle", "status", "attempts",
            "last_error", "created_at", "delivered_at",
        )
        private val RATING_COLUMNS = arrayOf("rating_id", "order_id", "restaurant_id", "stars", "comment", "created_at", "updated_at")
        private val MERCHANT_REVIEW_COLUMNS = arrayOf(
            "review_id", "restaurant_id", "author_name", "stars", "comment",
            "verified_order", "created_at", "updated_at", "resource_version",
        )
        private val COURIER_COLUMNS = arrayOf(
            "courier_id", "display_name", "vehicle_type", "rating",
            "completed_deliveries", "avatar_key", "fictional_profile",
            "resource_version", "updated_at",
        )
        private val DELIVERY_ASSIGNMENT_COLUMNS = arrayOf(
            "assignment_id", "order_id", "courier_id", "route_id", "status",
            "assigned_at", "picked_up_at", "completed_at", "resource_version", "updated_at",
        )
        private val DELIVERY_ROUTE_COLUMNS = arrayOf(
            "route_id", "assignment_id", "origin_label", "destination_label",
            "distance_m", "planned_duration_s", "traffic_level", "eta_at",
            "current_sample_sequence", "current_progress", "current_latitude",
            "current_longitude", "resource_version", "updated_at",
        )
        private val LOCATION_SAMPLE_COLUMNS = arrayOf(
            "sample_id", "route_id", "sequence", "latitude", "longitude",
            "progress", "speed_mps", "traffic_level", "eta_at", "recorded_at",
            "source", "resource_version",
        )
        private val SUPPORT_COLUMNS = arrayOf("support_id", "order_id", "topic", "message", "status", "created_at", "updated_at")
        private val REORDER_DRAFT_COLUMNS = arrayOf("draft_id", "source_order_id", "restaurant_id", "delivery_address", "status", "conflict_summary", "current_subtotal", "created_at", "updated_at")
        private val REORDER_ITEM_COLUMNS = arrayOf("draft_item_id", "draft_id", "menu_item_id", "quantity", "original_unit_price", "current_unit_price", "special_instructions", "availability")
    }
}
