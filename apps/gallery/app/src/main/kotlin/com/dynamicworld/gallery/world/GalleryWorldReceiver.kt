package com.dynamicworld.gallery.world

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Base64
import android.util.Log
import com.dynamicworld.gallery.EffectEmitter
import com.dynamicworld.gallery.database.GalleryDatabase
import com.dynamicworld.gallery.database.GalleryRuntime
import com.dynamicworld.gallery.domain.GalleryDomainService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/** Host-evaluator surface. The Agent never discovers or calls this receiver. */
class GalleryWorldReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        scope.launch {
            try {
                val database = GalleryDatabase.get(context)
                val domain = GalleryDomainService(context, database)
                when (intent.action) {
                    ACTION_RESET -> reset(database, domain, decode(intent, "task_seed_b64"))
                    ACTION_EVENT -> event(context, database, domain, decode(intent, "payload_b64"))
                    ACTION_QUERY -> Log.i(TAG, "items=${database.gallery().all().size}")
                }
                pending.setResultCode(Activity.RESULT_OK)
                pending.setResultData("gallery_applied")
            } catch (error: Exception) {
                Log.e(TAG, "world command failed", error)
                pending.setResultCode(Activity.RESULT_CANCELED)
                pending.setResultData("gallery_rejected:${error::class.java.simpleName}")
            } finally {
                pending.finish()
            }
        }
    }

    private suspend fun reset(database: GalleryDatabase, domain: GalleryDomainService, raw: String) {
        database.clearAllTables()
        val root = JSONObject(raw)
        val scenarioTime = root.optLong("scenario_time_ms", root.optLong("scenarioTimeMs", 0L))
            .takeIf { it > 0L } ?: System.currentTimeMillis()
        database.runtime().put(
            GalleryRuntime(
                "episode_id",
                root.optString("episode_id", root.optString("episodeId", "manual_reset")),
                scenarioTime,
            ),
        )
        database.runtime().put(
            GalleryRuntime(
                "task_id",
                root.optString("task_id", root.optString("taskId", "manual_reset")),
                scenarioTime,
            ),
        )
        database.runtime().put(GalleryRuntime("scenario_time_ms", scenarioTime.toString(), scenarioTime))
        database.runtime().put(
            GalleryRuntime("reset_generation", System.currentTimeMillis().toString(), scenarioTime),
        )
        val initial = root.optJSONObject("initial_state") ?: root.optJSONObject("initialState") ?: root
        val items = initial.optJSONArray("gallery_items") ?: initial.optJSONArray("media") ?: JSONArray()
        if (items.length() == 0) {
            domain.ensureSeeded()
        } else {
            repeat(items.length()) {
                database.gallery().put(domain.itemFromWorld(items.getJSONObject(it), scenarioTime))
            }
        }
    }

    private suspend fun event(
        context: Context,
        database: GalleryDatabase,
        domain: GalleryDomainService,
        raw: String,
    ) {
        val value = JSONObject(raw)
        val eventId = value.optString("event_id")
        require(eventId.isNotBlank()) { "missing_event_id" }
        val ledgerKey = "world_event:$eventId"
        if (database.runtime().get(ledgerKey) != null) return
        val occurredAt = value.optLong("occurred_at", System.currentTimeMillis())
        when (value.getString("type")) {
            "media_added" -> {
                val item = domain.itemFromWorld(value.getJSONObject("item"), occurredAt)
                domain.putWorldItem(item, "media_added", "world", occurredAt)
                EffectEmitter.emit(
                    context, "media_added", item.opaque_handle,
                    "A new item was added to ${item.album}", "world", eventId, occurredAt,
                )
            }
            "media_deleted" -> {
                val current = value.optString("opaque_handle").takeIf(String::isNotBlank)
                    ?.let { database.gallery().byHandle(it) }
                    ?: database.gallery().byMediaId(value.getString("media_id"))
                    ?: throw IllegalArgumentException("unknown_gallery_item")
                val deleted = current.copy(deleted = true, resource_version = current.resource_version + 1)
                domain.putWorldItem(deleted, "media_deleted", "world", occurredAt)
                EffectEmitter.emit(
                    context, "media_deleted", current.opaque_handle,
                    "An indexed Gallery item is no longer available", "world", eventId, occurredAt,
                )
            }
            "index_completed" -> {
                val current = database.gallery().byMediaId(value.getString("media_id"))
                    ?: throw IllegalArgumentException("unknown_gallery_item")
                val indexed = current.copy(indexed_at = occurredAt, resource_version = current.resource_version + 1)
                domain.putWorldItem(indexed, "index_completed", "world", occurredAt)
                EffectEmitter.emit(
                    context, "index_completed", current.opaque_handle,
                    "Gallery indexing finished", "world", eventId, occurredAt,
                )
            }
            else -> throw IllegalArgumentException("unsupported_gallery_world_event")
        }
        database.runtime().put(GalleryRuntime("scenario_time_ms", occurredAt.toString(), occurredAt))
        database.runtime().put(GalleryRuntime(ledgerKey, value.toString(), occurredAt))
    }

    private fun decode(intent: Intent, key: String): String {
        val encoded = intent.getStringExtra(key) ?: return "{}"
        return String(Base64.decode(encoded, Base64.DEFAULT), Charsets.UTF_8)
    }

    private companion object {
        const val TAG = "MosaicGalleryWorld"
        const val ACTION_RESET = "com.dynamicworld.gallery.RESET"
        const val ACTION_EVENT = "com.dynamicworld.gallery.WORLD_EVENT"
        const val ACTION_QUERY = "com.dynamicworld.gallery.QUERY_STATE"
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
