package com.dynamicworld.shopping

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
import com.dynamicworld.shopping.database.ShoppingDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

class ShoppingProvider : ContentProvider() {

    /** Authenticate on the Binder thread, before any coroutine changes caller identity. */
    private fun authorizeWorldCaller() {
        val uid = Binder.getCallingUid()
        if (uid != 0 && uid != 2000 && uid != Process.myUid()) {
            throw SecurityException("world control requires shell or app UID")
        }
    }

    companion object {
        const val AUTHORITY = "com.dynamicworld.shopping.provider"
        private const val PRODUCTS = 1
        private const val CART = 2
        private const val ORDERS = 3
        private const val AUDIT = 4
        private const val STATE = 5
        private const val ORDER_LINES = 6
        private const val ADDRESSES = 7
        private const val DELIVERY_OPTIONS = 8
        private const val SEARCH_PREFERENCE = 9
        private const val REVIEWS = 10
        private const val SUPPORT = 11
        private val matcher = UriMatcher(UriMatcher.NO_MATCH).apply {
            addURI(AUTHORITY, "products", PRODUCTS)
            addURI(AUTHORITY, "cart", CART)
            addURI(AUTHORITY, "orders", ORDERS)
            addURI(AUTHORITY, "audit", AUDIT)
            addURI(AUTHORITY, "state", STATE)
            addURI(AUTHORITY, "order_lines", ORDER_LINES)
            addURI(AUTHORITY, "addresses", ADDRESSES)
            addURI(AUTHORITY, "delivery_options", DELIVERY_OPTIONS)
            addURI(AUTHORITY, "search_preference", SEARCH_PREFERENCE)
            addURI(AUTHORITY, "reviews", REVIEWS)
            addURI(AUTHORITY, "support", SUPPORT)
        }
        private val SNAPSHOT_TABLES = listOf(
            Triple("products", "products", "sku"),
            Triple("reviews", "product_reviews", "review_id"),
            Triple("cart", "cart_items", "sku"),
            Triple("orders", "orders", "order_id"),
            Triple("order_lines", "order_lines", "order_id, id"),
            Triple("support", "support_requests", "support_id"),
            Triple("addresses", "shopping_addresses", "address_id"),
            Triple("delivery_options", "delivery_options", "option_id"),
            Triple("search_preference", "search_preferences", "preference_id"),
            Triple("audit", "audit_events", "id"),
            Triple("state", "app_runtime_state", "key"),
        )
    }

    private lateinit var database: ShoppingDatabase

    override fun onCreate(): Boolean {
        val appContext = context?.applicationContext ?: return false
        database = ShoppingDatabase.get(appContext)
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
            PRODUCTS -> MatrixCursor(arrayOf(
                "sku", "product_id", "title", "brand", "category", "seller", "description",
                "price_minor", "currency", "stock_count", "available", "rating",
                "delivery_days", "variant_label", "option_values", "resource_version", "updated_at",
            )).apply {
                database.productDao().getAll().forEach { row ->
                    addRow(arrayOf(
                        row.sku, row.product_id, row.title, row.brand, row.category, row.seller,
                        row.description, row.price_minor, row.currency, row.stock_count,
                        if (row.available) 1 else 0, row.rating, row.delivery_days,
                        row.variant_label, row.option_values,
                        row.resource_version, row.updated_at,
                    ))
                }
            }
            CART -> MatrixCursor(arrayOf(
                "sku", "quantity", "unit_price_minor", "observed_resource_version", "added_at",
            )).apply {
                database.cartDao().getAll().forEach { row ->
                    addRow(arrayOf(row.sku, row.quantity, row.unit_price_minor, row.observed_resource_version, row.added_at))
                }
            }
            ORDER_LINES -> MatrixCursor(arrayOf(
                "id", "order_id", "sku", "title_snapshot", "variant_snapshot", "quantity", "unit_price_minor", "fulfillment_status",
            )).apply {
                database.orderLineDao().getAll().forEach { row ->
                    addRow(arrayOf(row.id, row.order_id, row.sku, row.title_snapshot, row.variant_snapshot, row.quantity, row.unit_price_minor, row.fulfillment_status))
                }
            }
            ORDERS -> MatrixCursor(arrayOf(
                "order_id", "status", "total_minor", "currency", "item_summary",
                "delivery_address_snapshot", "delivery_option_snapshot", "delivery_fee_minor",
                "delivery_eta_ms", "tracking_status", "resource_version", "created_at", "updated_at",
                "checkout_id", "payment_id", "payment_receipt_id", "payment_result_version",
                "payment_result_idempotency_key", "settled_amount_minor",
            )).apply {
                database.orderDao().getAll().forEach { row ->
                    addRow(arrayOf(
                        row.order_id, row.status, row.total_minor, row.currency,
                        row.item_summary, row.delivery_address_snapshot,
                        row.delivery_option_snapshot, row.delivery_fee_minor,
                        row.delivery_eta_ms, row.tracking_status,
                        row.resource_version, row.created_at, row.updated_at,
                        row.checkout_id, row.payment_id, row.payment_receipt_id,
                        row.payment_result_version, row.payment_result_idempotency_key,
                        row.settled_amount_minor,
                    ))
                }
            }
            ADDRESSES -> MatrixCursor(arrayOf(
                "address_id", "label", "recipient", "line1", "city_region", "postal_code",
                "delivery_instructions", "is_selected", "is_validated", "updated_at",
            )).apply {
                database.shoppingAddressDao().getAll().forEach { row ->
                    addRow(arrayOf(
                        row.address_id, row.label, row.recipient, row.line1, row.city_region,
                        row.postal_code, row.delivery_instructions, if (row.is_selected) 1 else 0,
                        if (row.is_validated) 1 else 0, row.updated_at,
                    ))
                }
            }
            DELIVERY_OPTIONS -> MatrixCursor(arrayOf(
                "option_id", "label", "description", "fee_minor", "eta_days",
                "is_selected", "available", "updated_at",
            )).apply {
                database.deliveryOptionDao().getAll().forEach { row ->
                    addRow(arrayOf(
                        row.option_id, row.label, row.description, row.fee_minor, row.eta_days,
                        if (row.is_selected) 1 else 0, if (row.available) 1 else 0, row.updated_at,
                    ))
                }
            }
            SEARCH_PREFERENCE -> MatrixCursor(arrayOf(
                "preference_id", "query", "category", "availability_filter", "sort_mode",
                "results_open", "updated_at",
            )).apply {
                database.searchPreferenceDao().getCurrent()?.let { row ->
                    addRow(arrayOf(
                        row.preference_id, row.query, row.category, row.availability_filter,
                        row.sort_mode, if (row.results_open) 1 else 0, row.updated_at,
                    ))
                }
            }
            REVIEWS -> MatrixCursor(arrayOf("review_id", "sku", "rating", "title", "body", "author_label", "verified_purchase", "media_type", "created_at", "helpful_count")).apply {
                database.productReviewDao().getAll().forEach { row ->
                    addRow(arrayOf(row.review_id, row.sku, row.rating, row.title, row.body, row.author_label, if (row.verified_purchase) 1 else 0, row.media_type, row.created_at, row.helpful_count))
                }
            }
            SUPPORT -> MatrixCursor(arrayOf("support_id", "order_id", "topic", "message", "status", "created_at", "updated_at")).apply {
                database.supportRequestDao().getAll().forEach { row ->
                    addRow(arrayOf(row.support_id, row.order_id, row.topic, row.message, row.status, row.created_at, row.updated_at))
                }
            }
            AUDIT -> MatrixCursor(arrayOf(
                "id", "event_type", "object_handle", "actor", "details", "timestamp",
            )).apply {
                database.auditDao().getAll().forEach { row ->
                    addRow(arrayOf(
                        row.id, row.event_type, row.object_handle, row.actor,
                        row.details, row.timestamp,
                    ))
                }
            }
            STATE -> MatrixCursor(arrayOf("key", "value", "updated_at")).apply {
                database.runtimeDao().getAll().forEach { row ->
                    addRow(arrayOf(row.key, row.value, row.updated_at))
                }
            }
            else -> null
        }
    }

    override fun getType(uri: Uri): String = "vnd.android.cursor.dir/vnd.$AUTHORITY.state"

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        authorizeWorldCaller()
        return callWorld(method, arg, extras)
    }

    private fun callWorld(method: String, arg: String?, extras: Bundle?): Bundle =
        runBlocking(Dispatchers.IO) {
            val result = when (method) {
                "shopping_snapshot_v1" -> {
                    val payload = buildSnapshotJson().toString().toByteArray(Charsets.UTF_8)
                    Bundle().apply {
                        putBoolean("ok", true)
                        putInt("schema_version", 1)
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

    private suspend fun buildSnapshotJson(): JSONObject = database.withTransaction {
        JSONObject().apply {
            SNAPSHOT_TABLES.forEach { (surface, table, orderBy) ->
                put(surface, readTable(table, orderBy))
            }
        }
    }

    private fun readTable(table: String, orderBy: String): JSONArray {
        val rows = JSONArray()
        database.openHelper.readableDatabase
            .query("SELECT * FROM `$table` ORDER BY $orderBy")
            .use { cursor ->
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

    private fun Bundle.withJsonEnvelope(): Bundle = apply {
        val envelope = JSONObject()
        keySet().filter { it != "result_json" }.sorted().forEach { key ->
            envelope.put(key, get(key) ?: JSONObject.NULL)
        }
        clear()
        putString("result_json", envelope.toString())
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<String>?,
    ): Int = 0
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int = 0

}
