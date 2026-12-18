package com.dynamicworld.healthmanager.appfunctions

import androidx.room.withTransaction
import com.dynamicworld.healthmanager.database.HealthDatabase
import com.dynamicworld.healthmanager.domain.HealthQueryPolicy
import com.dynamicworld.healthmanager.domain.HealthReadingTimePolicy
import org.osnative.appfunctions.LocalAppFunctionService
import org.json.JSONArray
import org.json.JSONObject

/** Read-only projections of the product Room state; no evaluator receiver/provider calls. */
class HealthAppFunctionService : LocalAppFunctionService() {
    override val metadataAsset = "healthmanager_app_functions.xml"

    override suspend fun execute(function: String, args: JSONObject, caller: String): JSONObject {
        val db = HealthDatabase.getDatabase(this)
        return db.withTransaction {
            val now = com.dynamicworld.systemstate.AppClock.now(db.appRuntimeStateDao().get("scenario_time_ms")?.value?.toLongOrNull())
            val result = JSONObject().put("schema", "local_response_v1").put("as_of", now)
                .put("timezone_id", HealthReadingTimePolicy.TIME_ZONE_ID)
            val items: List<JSONObject> = when (function) {
                "get_medications" -> db.medicationDao().getActive().map { JSONObject()
                    .put("handle", it.handle).put("name", it.name).put("dose", it.dose).put("schedule", it.schedule)
                    .put("active", it.active).put("remaining_count", it.remaining_count).put("refill_threshold", it.refill_threshold)
                    .put("last_taken_at", it.last_taken_at) }
                "get_sync_state" -> listOfNotNull(db.syncStateDao().get()?.let { JSONObject()
                    .put("wearable_connected", it.wearable_connected).put("last_sync_status", it.last_sync_status)
                    .put("last_sync_error", it.last_sync_error).put("pending_readings_count", it.pending_readings_count)
                    .put("updated_at", it.updated_at) })
                else -> {
                    val days = args.optLong("last_days", 7)
                    val selected = HealthQueryPolicy.select(db.vitalReadingDao().getAll(), function, days, args.optString("source"), now)
                    result.put("last_days", days).put("total_count", selected.size).put("truncated", selected.size > 200)
                    selected.take(200).map { JSONObject().put("handle", it.handle).put("metric", it.type)
                        .put("value_json", HealthQueryPolicy.publicValueJson(it.value_json)).put("unit", it.unit).put("timestamp", it.timestamp)
                        .put("time_display", HealthReadingTimePolicy.dateTime(it.timestamp))
                        .put("source", HealthQueryPolicy.publicSource(it.source)).put("severity", it.severity) }
                }
            }
            result.put("count", items.size).put("items", JSONArray(items))
        }
    }
}
