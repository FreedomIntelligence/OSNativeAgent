package com.dynamicworld.healthmanager.domain

import android.content.Context
import androidx.room.withTransaction
import com.dynamicworld.healthmanager.database.*
import com.dynamicworld.systemstate.AndroidSystemStateProbe
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** GUI and connector commands consume the same durable measurements. */
class WearableSyncService(
    private val context: Context,
    private val database: HealthDatabase,
    private val networkAvailable: () -> Boolean = { AndroidSystemStateProbe.networkAvailable(context) },
    private val registerRecovery: ((Context) -> Unit)? = null,
    private val publishPending: suspend (Context, HealthDatabase) -> Unit = { ctx, db -> HealthNotificationOutbox.drain(ctx, db) },
) {
    suspend fun synchronize(now: Long, actor: String): SyncState {
        val online = networkAvailable()
        val mutation: suspend () -> SyncState = {
          database.withTransaction {
            val before = database.syncStateDao().get() ?: SyncState()
            val pending = database.pendingWearableReadingDao().pending()
            val error = when {
                !before.wearable_connected -> "device_disconnected"
                database.appRuntimeStateDao().get("consent_wearable")?.value != "true" -> "consent_required"
                !online -> "network_unavailable"
                pending.isEmpty() && before.pending_readings_count > 0 -> "pending_data_unavailable"
                before.pending_readings_count != pending.size -> "pending_data_mismatch"
                pending.any { it.measured_at > now } -> "measurement_time_in_future"
                else -> ""
            }
            val status = when (error) {
                "device_disconnected", "consent_required" -> "blocked"
                "" -> "success"
                else -> "failed"
            }
            if (error.isEmpty()) {
                pending.forEach { reading ->
                    val handle = "vital_reading_handle_wearable_${reading.source_id}"
                    val id = database.vitalReadingDao().upsertByHandle(VitalReading(
                        handle = handle, type = reading.type, value_json = reading.value_json,
                        unit = reading.unit, timestamp = reading.measured_at, source = "wearable_sync",
                        severity = reading.severity,
                    ))
                    database.scopedHandleDao().insert(ScopedHandle(handle, "vital_reading", id, now))
                    database.pendingWearableReadingDao().update(reading.copy(status = "imported", imported_handle = handle))
                }
            }
            val after = before.copy(
                last_sync_status = status, last_sync_error = error,
                pending_readings_count = if (error.isEmpty()) 0 else maxOf(before.pending_readings_count, pending.size),
                updated_at = now,
            )
            database.syncStateDao().insert(after)
            val effect = when {
                error.isNotEmpty() -> "wearable_sync_$status"
                pending.isEmpty() -> "wearable_sync_noop"
                else -> "wearable_sync_success"
            }
            database.auditEventDao().insert(AuditEvent(
                event_type = effect,
                details = JSONObject().put("actor", actor).put("imported_count", if (error.isEmpty()) pending.size else 0)
                    .put("error", error).toString(),
                authority = "health.vitals.write", object_handle = "health_sync_handle_wearable",
                result = if (error.isEmpty()) "success" else status, timestamp = now,
            ))
            if (pending.isNotEmpty() && error.isEmpty()) {
                HealthNotificationOutbox.enqueue(database, "wearable_sync_${UUID.randomUUID()}",
                    "wearable_sync_success", "health_sync_handle_wearable", "Wearable sync completed", now)
            }
            after
          }
        }
        val result = if (registerRecovery == null) HealthNotificationOutbox.commit(context, block = mutation)
            else HealthNotificationOutbox.commit(context, registerRecovery, mutation)
        publishPending(context, database)
        return result
    }

    companion object {
        /** Replace only pending connector content; imported identities remain durable. */
        suspend fun replacePending(database: HealthDatabase, rows: JSONArray) {
            val readings = (0 until rows.length()).map { index ->
                val row = rows.getJSONObject(index)
                val id = row.getString("source_id").trim()
                val type = row.getString("type").trim()
                val measuredAt = row.getLong("measured_at")
                require(id.length in 1..200 && type.isNotBlank() && measuredAt > 0) { "invalid pending wearable reading" }
                val rawValue = row.get("value")
                require(rawValue != JSONObject.NULL && (rawValue !is JSONObject || rawValue.length() > 0)) {
                    "pending wearable reading requires content"
                }
                val values = row.optJSONObject("value") ?: JSONObject().put("value", rawValue)
                PendingWearableReading(id, type, values.toString(), row.optString("unit"), measuredAt,
                    row.optString("severity", "normal"))
            }
            require(readings.map { it.source_id }.toSet().size == readings.size) { "duplicate wearable source_id" }
            database.withTransaction {
                database.pendingWearableReadingDao().clearPending()
                readings.forEach { row ->
                    val existing = database.pendingWearableReadingDao().get(row.source_id)
                    if (existing == null) database.pendingWearableReadingDao().insert(row)
                    else require(existing.copy(status = "pending", imported_handle = "", value_json = row.value_json) == row &&
                        com.google.gson.JsonParser.parseString(existing.value_json) == com.google.gson.JsonParser.parseString(row.value_json)) {
                        "wearable source_id was reused with different content"
                    }
                }
            }
        }
    }
}
