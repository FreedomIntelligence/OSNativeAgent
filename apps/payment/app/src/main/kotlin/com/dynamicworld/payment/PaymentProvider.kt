package com.dynamicworld.payment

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
import android.util.Log
import androidx.room.withTransaction
import com.dynamicworld.payment.database.PaymentDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/** Canonical Payment truth/readback interface used by the Python/ADB evaluator. */
class PaymentProvider : ContentProvider() {

    /** Authenticate on the Binder thread, before any coroutine changes caller identity. */
    private fun authorizeWorldCaller() {
        val uid = Binder.getCallingUid()
        if (uid != 0 && uid != 2000 && uid != Process.myUid()) {
            throw SecurityException("world control requires shell or app UID")
        }
    }

    companion object {
        const val AUTHORITY = "com.dynamicworld.payment.provider"
        private const val PENDING = 1
        private const val METHODS = 2
        private const val PAYMENTS = 3
        private const val AUDIT = 4
        private const val STATE = 5
        private const val RECEIPTS = 6
        private val uriMatcher = UriMatcher(UriMatcher.NO_MATCH).apply {
            addURI(AUTHORITY, "pending", PENDING)
            addURI(AUTHORITY, "methods", METHODS)
            addURI(AUTHORITY, "payments", PAYMENTS)
            addURI(AUTHORITY, "audit", AUDIT)
            addURI(AUTHORITY, "state", STATE)
            addURI(AUTHORITY, "receipts", RECEIPTS)
        }
        private val SNAPSHOT_TABLES = listOf(
            Triple("pending", "pending_payments", "checkout_id"),
            Triple("methods", "payment_methods", "method_id"),
            Triple("payments", "payments", "payment_id"),
            Triple("receipts", "operation_receipts", "created_at, receipt_id"),
            // Preserve the public provider/DAO ordering: newest audit first.
            Triple("audit", "audit_events", "id DESC"),
            Triple("state", "app_runtime_state", "key"),
        )
    }

    private lateinit var db: PaymentDatabase

    override fun onCreate(): Boolean {
        db = PaymentDatabase.getDatabase(context!!)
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
        return when (uriMatcher.match(uri)) {
            PENDING -> queryPending()
            METHODS -> queryMethods()
            PAYMENTS -> queryPayments()
            AUDIT -> queryAudit()
            STATE -> queryState()
            RECEIPTS -> queryReceipts()
            else -> null
        }
    }

    private fun queryPending(): Cursor {
        val c = MatrixCursor(arrayOf(
            "checkout_id", "idempotency_key", "request_fingerprint", "source_app",
            "order_handle", "merchant", "amount", "typical_amount", "status",
            "status_reason", "next_attempt_outcome", "expires_at",
            "version", "created_at", "updated_at",
        ))
        for (p in db.pendingPaymentDao().getAll()) c.addRow(arrayOf(
            p.checkout_id, p.idempotency_key, p.request_fingerprint, p.source_app,
            p.order_handle, p.merchant, p.amount, p.typical_amount, p.status,
            p.status_reason, p.next_attempt_outcome, p.expires_at,
            p.version, p.created_at, p.updated_at,
        ))
        return c
    }

    private fun queryMethods(): Cursor {
        val c = MatrixCursor(arrayOf(
            "method_id", "type", "card_last4", "label", "is_default",
            "version", "created_at", "updated_at",
        ))
        for (m in db.paymentMethodDao().getAll()) c.addRow(arrayOf(
            m.method_id, m.type, m.card_last4, m.label, if (m.is_default) 1 else 0,
            m.version, m.created_at, m.updated_at,
        ))
        return c
    }

    private fun queryPayments(): Cursor {
        val c = MatrixCursor(arrayOf(
            "payment_id", "checkout_id", "order_handle", "method_id", "amount",
            "user_confirmed", "status", "version", "receipt_id", "created_at",
        ))
        for (p in db.paymentDao().getAll()) c.addRow(arrayOf(
            p.payment_id, p.checkout_id, p.order_handle, p.method_id, p.amount,
            if (p.user_confirmed) 1 else 0, p.status, p.version, p.receipt_id, p.created_at,
        ))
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

    private fun queryReceipts(): Cursor {
        val c = MatrixCursor(arrayOf(
            "receipt_id", "operation", "idempotency_key", "checkout_id", "payment_id",
            "outcome", "object_version", "payload_fingerprint", "detail", "created_at",
        ))
        for (r in db.operationReceiptDao().getAll()) c.addRow(arrayOf(
            r.receipt_id, r.operation, r.idempotency_key, r.checkout_id, r.payment_id,
            r.outcome, r.object_version, r.payload_fingerprint, r.detail, r.created_at,
        ))
        return c
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        authorizeWorldCaller()
        return callWorld(method, arg, extras)
    }

    private fun callWorld(method: String, arg: String?, extras: Bundle?): Bundle =
        runBlocking(Dispatchers.IO) {
            val result = when (method) {
                "payment_snapshot_v1" -> {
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

    private suspend fun buildSnapshotJson(): JSONObject = db.withTransaction {
        JSONObject().apply {
            SNAPSHOT_TABLES.forEach { (surface, table, orderBy) ->
                put(surface, readTable(table, orderBy))
            }
        }
    }

    private fun readTable(table: String, orderBy: String): JSONArray {
        val rows = JSONArray()
        db.openHelper.readableDatabase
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

    override fun getType(uri: Uri): String = "vnd.android.cursor.dir/vnd.$AUTHORITY.item"
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<String>?): Int = 0
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int = 0

}
