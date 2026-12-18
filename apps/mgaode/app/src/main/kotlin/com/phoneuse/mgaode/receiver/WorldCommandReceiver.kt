package com.phoneuse.mgaode.receiver

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.phoneuse.mgaode.data.GaodeDatabase
import com.phoneuse.mgaode.data.SeedLoader
import com.phoneuse.mgaode.data.SeedProvenance
import com.phoneuse.mgaode.data.WorldBus
import org.json.JSONObject

/** Deterministic RESET and route/traffic update boundary. */
class WorldCommandReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_RESET = "com.phoneuse.mgaode.RESET"
        const val ACTION_INJECT = "com.phoneuse.mgaode.INJECT"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val pendingResult = goAsync()
        Thread {
            try {
                when (intent.action) {
                    ACTION_RESET -> {
                        val provenance = SeedLoader.resetToBaseline(context, intent.getStringExtra("catalog_variant"))
                        intent.getStringExtra("initial_favorites")?.let { raw ->
                            val ids = org.json.JSONArray(raw)
                            require(ids.length() <= 20) { "too many initial favorites" }
                            val db = GaodeDatabase(context)
                            (0 until ids.length()).map { ids.getInt(it) }.distinct().forEach { id ->
                                val poi = requireNotNull(SeedLoader.getPOI(context, id)) { "unknown initial favorite" }
                                db.addFavorite(poi.id, poi.name, poi.category)
                            }
                        }
                        WorldBus.bump()
                        pendingResult.setResult(
                            Activity.RESULT_OK,
                            resetResult(provenance).toString(),
                            null,
                        )
                    }
                    ACTION_INJECT -> handleInject(context, intent)
                }
            } catch (failure: Exception) {
                pendingResult.setResult(
                    Activity.RESULT_CANCELED,
                    JSONObject()
                        .put("outcome", "rejected")
                        .put("reason", "reset_or_inject_failed")
                        .put("message", failure.message.orEmpty().take(300))
                        .toString(),
                    null,
                )
            } finally {
                pendingResult.finish()
            }
        }.start()
    }

    private fun handleInject(context: Context, intent: Intent) {
        SeedLoader.load(context)
        val db = GaodeDatabase(context)
        val eventType = intent.getStringExtra("event_type")?.trim().orEmpty()
        val eventId = intent.getStringExtra("event_id")?.trim().orEmpty()
        val routeId = if (intent.hasExtra("route_id")) intent.getIntExtra("route_id", 0) else 0
        val logicalTs = if (intent.hasExtra("logical_ts")) {
            intent.getLongExtra("logical_ts", Long.MIN_VALUE)
        } else {
            Long.MIN_VALUE
        }
        val mode = intent.getStringExtra("mode")?.trim().orEmpty()
        val etaMinutes = if (intent.hasExtra("eta_minutes")) {
            intent.getIntExtra("eta_minutes", -1)
        } else {
            -1
        }
        val trafficLevel = intent.getStringExtra("traffic_level")?.trim().orEmpty()
        val incident = intent.getStringExtra("incident")
        val reason = when {
            eventType != "route_update" -> "unsupported_event_type"
            eventId.isBlank() -> "missing_event_id"
            routeId <= 0 -> "missing_route_id"
            logicalTs == Long.MIN_VALUE -> "missing_logical_ts"
            mode.isBlank() -> "missing_mode"
            etaMinutes < 0 -> "missing_eta_minutes"
            trafficLevel.isBlank() -> "missing_traffic_level"
            else -> null
        }
        if (reason != null) {
            logRejected(db, eventId, routeId, logicalTs, reason)
            return
        }

        val payload = JSONObject()
            .put("event_type", "route_update")
            .put("event_id", eventId)
            .put("route_id", routeId)
            .put("logical_ts", logicalTs)
            .put("mode", mode)
            .put("eta_minutes", etaMinutes)
            .put("traffic_level", trafficLevel)
            .put("incident", incident ?: JSONObject.NULL)
            .toString()
        val result = db.applyRouteUpdateEvent(
            eventId,
            routeId,
            mode,
            etaMinutes,
            trafficLevel,
            incident,
            logicalTs,
            payload
        )
        if (result.outcome == "accepted") WorldBus.bump()
    }

    private fun logRejected(
        db: GaodeDatabase,
        eventId: String,
        routeId: Int,
        logicalTs: Long,
        reason: String
    ) {
        db.logEvent(
            eventType = "inject_route_update",
            targetType = "route",
            targetId = routeId.takeIf { it > 0 },
            payload = JSONObject().put("result", "rejected").put("reason", reason).toString(),
            eventId = eventId.takeIf { it.isNotBlank() },
            result = "rejected",
            createdAt = (logicalTs.takeUnless { it == Long.MIN_VALUE }
                ?: System.currentTimeMillis()).toString()
        )
    }

    private fun resetResult(value: SeedProvenance): JSONObject = JSONObject()
        .put("outcome", "accepted")
        .put("seed_version", value.seedVersion)
        .put("seed_schema_version", value.seedSchemaVersion)
        .put("database_schema_version", value.databaseSchemaVersion)
        .put("source", value.source)
        .put("seed_sha256", value.seedSha256)
        .put("reset_generation", value.resetGeneration)
        .put("poi_count", value.poiCount)
        .put("route_count", value.routeCount)
}
