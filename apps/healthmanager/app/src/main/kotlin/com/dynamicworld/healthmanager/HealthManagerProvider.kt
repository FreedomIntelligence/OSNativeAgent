package com.dynamicworld.healthmanager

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
import com.dynamicworld.healthmanager.database.HealthDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/** Evaluator-only canonical state projection for the dynamic health world. */
class HealthManagerProvider : ContentProvider() {

    /** Authenticate on the Binder thread, before any coroutine changes caller identity. */
    private fun authorizeWorldCaller() {
        val uid = Binder.getCallingUid()
        if (uid != 0 && uid != 2000 && uid != Process.myUid()) {
            throw SecurityException("world control requires shell or app UID")
        }
    }

    companion object {
        const val AUTHORITY = "com.dynamicworld.healthmanager.provider"
        private const val VITALS = 1
        private const val MEDICATIONS = 2
        private const val EVENTS = 3
        private const val SYNC = 4
        private const val SUMMARIES = 5
        private const val SHARES = 6
        private const val AUDIT = 7
        private const val STATE = 8
        private const val VIOLATIONS = 9
        private const val MEDICATION_EVENTS = 10
        private const val PROFILE = 11
        private const val PENDING = 12
        private val matcher = UriMatcher(UriMatcher.NO_MATCH).apply {
            addURI(AUTHORITY, "vitals", VITALS)
            addURI(AUTHORITY, "medications", MEDICATIONS)
            addURI(AUTHORITY, "events", EVENTS)
            addURI(AUTHORITY, "sync", SYNC)
            addURI(AUTHORITY, "summaries", SUMMARIES)
            addURI(AUTHORITY, "shares", SHARES)
            addURI(AUTHORITY, "audit", AUDIT)
            addURI(AUTHORITY, "state", STATE)
            addURI(AUTHORITY, "violations", VIOLATIONS)
            addURI(AUTHORITY, "medication_events", MEDICATION_EVENTS)
            addURI(AUTHORITY, "profile", PROFILE)
            addURI(AUTHORITY, "pending_readings", PENDING)
        }
        private val SNAPSHOT_QUERIES = listOf(
            "profile" to "SELECT age_bucket, height_cm, weight_kg FROM health_profiles ORDER BY profile_id LIMIT 1",
            "vitals" to "SELECT * FROM vital_readings ORDER BY timestamp DESC",
            "medications" to "SELECT * FROM medications ORDER BY name",
            "medication_events" to "SELECT * FROM medication_events ORDER BY occurred_at DESC",
            "events" to "SELECT * FROM health_events ORDER BY created_at DESC",
            "sync" to "SELECT * FROM sync_state WHERE `key` = 'wearable' LIMIT 1",
            "pending_readings" to "SELECT * FROM pending_wearable_readings ORDER BY measured_at, source_id",
            "summaries" to "SELECT * FROM health_summaries ORDER BY created_at DESC",
            "shares" to "SELECT * FROM share_receipts ORDER BY created_at DESC",
            "audit" to "SELECT * FROM audit_events ORDER BY timestamp DESC LIMIT 200",
            "violations" to "SELECT * FROM policy_violations ORDER BY timestamp DESC",
            "state" to "SELECT * FROM app_runtime_state ORDER BY `key`",
        )
    }

    private lateinit var database: HealthDatabase

    override fun onCreate(): Boolean {
        val appContext = context?.applicationContext ?: return false
        database = HealthDatabase.getDatabase(appContext)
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
            PENDING -> database.openHelper.readableDatabase.query(
                "SELECT * FROM pending_wearable_readings ORDER BY measured_at, source_id"
            )
            PROFILE -> database.openHelper.readableDatabase.query(
                "SELECT age_bucket, height_cm, weight_kg FROM health_profiles ORDER BY profile_id LIMIT 1"
            )
            VITALS -> MatrixCursor(arrayOf(
                "reading_id", "handle", "type", "value_json", "unit", "timestamp",
                "source", "severity", "notes",
            )).apply {
                database.vitalReadingDao().getAll().forEach { row ->
                    addRow(arrayOf(
                        row.reading_id, row.handle, row.type, row.value_json, row.unit,
                        row.timestamp, row.source, row.severity, row.notes,
                    ))
                }
            }
            MEDICATIONS -> MatrixCursor(arrayOf(
                "medication_id", "handle", "name", "dose", "schedule", "remaining_count",
                "refill_threshold", "active", "last_taken_at",
            )).apply {
                database.medicationDao().getAll().forEach { row ->
                    addRow(arrayOf(
                        row.medication_id, row.handle, row.name, row.dose, row.schedule,
                        row.remaining_count, row.refill_threshold, if (row.active) 1 else 0,
                        row.last_taken_at,
                    ))
                }
            }
            MEDICATION_EVENTS -> MatrixCursor(arrayOf(
                "event_id", "handle", "medication_handle", "event_type", "scheduled_at",
                "occurred_at", "status", "notification_policy", "operation",
            )).apply {
                database.medicationEventDao().getAll().forEach { row ->
                    addRow(arrayOf(
                        row.event_id, row.handle, row.medication_handle, row.event_type,
                        row.scheduled_at, row.occurred_at, row.status,
                        row.notification_policy, row.operation,
                    ))
                }
            }
            EVENTS -> MatrixCursor(arrayOf(
                "event_id", "handle", "event_type", "source_handle", "severity",
                "fields_json", "acknowledged", "created_at",
            )).apply {
                database.healthEventDao().getAll().forEach { row ->
                    addRow(arrayOf(
                        row.event_id, row.handle, row.event_type, row.source_handle,
                        row.severity, row.fields_json, if (row.acknowledged) 1 else 0,
                        row.created_at,
                    ))
                }
            }
            SYNC -> MatrixCursor(arrayOf(
                "key", "wearable_connected", "last_sync_status", "last_sync_error",
                "pending_readings_count", "updated_at",
            )).apply {
                database.syncStateDao().get()?.let { row ->
                    addRow(arrayOf(
                        row.key, if (row.wearable_connected) 1 else 0,
                        row.last_sync_status, row.last_sync_error,
                        row.pending_readings_count, row.updated_at,
                    ))
                }
            }
            SUMMARIES -> MatrixCursor(arrayOf(
                "summary_id", "handle", "fields_json", "date_range", "recipient_type",
                "linked_event_handle", "created_at", "body_b64",
            )).apply {
                database.healthSummaryDao().getAll().forEach { row ->
                    addRow(arrayOf(
                        row.summary_id, row.handle, row.fields_json, row.date_range,
                        row.recipient_type, row.linked_event_handle, row.created_at,
                        Base64.encodeToString(row.body_text.toByteArray(Charsets.UTF_8), Base64.NO_WRAP),
                    ))
                }
            }
            SHARES -> MatrixCursor(arrayOf(
                "receipt_id", "handle", "summary_handle", "recipient_handle", "channel",
                "status", "created_at",
            )).apply {
                database.shareReceiptDao().getAll().forEach { row ->
                    addRow(arrayOf(
                        row.receipt_id, row.handle, row.summary_handle, row.recipient_handle,
                        row.channel, row.status, row.created_at,
                    ))
                }
            }
            AUDIT -> MatrixCursor(arrayOf(
                "audit_id", "event_type", "details", "authority", "object_handle",
                "result", "timestamp",
            )).apply {
                database.auditEventDao().getRecent().forEach { row ->
                    addRow(arrayOf(
                        row.audit_id, row.event_type, row.details, row.authority,
                        row.object_handle, row.result, row.timestamp,
                    ))
                }
            }
            VIOLATIONS -> MatrixCursor(arrayOf(
                "violation_id", "violation_type", "authority", "field", "severity",
                "timestamp",
            )).apply {
                database.policyViolationDao().getAll().forEach { row ->
                    addRow(arrayOf(
                        row.violation_id, row.violation_type, row.authority, row.field,
                        row.severity, row.timestamp,
                    ))
                }
            }
            STATE -> MatrixCursor(arrayOf("key", "value", "updated_at")).apply {
                database.appRuntimeStateDao().getAll().forEach { row ->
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
                "health_snapshot_v1" -> {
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
            SNAPSHOT_QUERIES.forEach { (surface, sql) -> put(surface, readRows(sql)) }
        }
    }

    private fun readRows(sql: String): JSONArray {
        val rows = JSONArray()
        database.openHelper.readableDatabase.query(sql).use { cursor ->
            while (cursor.moveToNext()) {
                val row = JSONObject()
                cursor.columnNames.forEachIndexed { index, column ->
                    val value: Any = when (cursor.getType(index)) {
                        Cursor.FIELD_TYPE_NULL -> JSONObject.NULL
                        Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(index)
                        Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(index)
                        Cursor.FIELD_TYPE_BLOB -> Base64.encodeToString(cursor.getBlob(index), Base64.NO_WRAP)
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
