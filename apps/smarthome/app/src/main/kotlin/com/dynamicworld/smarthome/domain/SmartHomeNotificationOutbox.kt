package com.dynamicworld.smarthome.domain

import android.content.Context
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import androidx.room.withTransaction
import com.dynamicworld.smarthome.EffectEmitter
import com.dynamicworld.smarthome.NotificationPublication
import com.dynamicworld.smarthome.database.entities.AppRuntimeState
import com.dynamicworld.smarthome.database.SmartHomeDatabase
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/** Durable publication, separate from system-receiver delivery evidence. */
object SmartHomeNotificationOutbox {
    private const val PREFIX = "notification_outbox:"
    private val lifecycle = Mutex()

    suspend fun <T> duringReset(block: suspend () -> T): T = lifecycle.withLock { block() }

    /** A job cannot observe the pre-commit queue while this mutex is held. */
    suspend fun <T> commit(context: Context, block: suspend () -> T): T = lifecycle.withLock {
        val scheduler = requireNotNull(context.getSystemService(JobScheduler::class.java))
        val job = JobInfo.Builder(0x4f534e50, ComponentName(context, SmartHomeNotificationJobService::class.java))
            .setPersisted(true).setMinimumLatency(1_000L)
            .setBackoffCriteria(30_000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL).build()
        // Always replace: a finishing old job may still appear in getPendingJob.
        check(scheduler.schedule(job) == JobScheduler.RESULT_SUCCESS) { "cannot schedule notification recovery" }
        block()
    }

    suspend fun runScheduled(context: Context, db: SmartHomeDatabase, finished: (Boolean) -> Unit) = lifecycle.withLock {
        try {
            drainLocked(context, db)
            finished(db.appRuntimeStateDao().getAll().any {
                it.key.startsWith(PREFIX) && JSONObject(it.value).optString("state") == "pending"
            })
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            finished(true)
        }
    }

    suspend fun enqueue(db: SmartHomeDatabase, id: String, type: String, handle: String,
                        summary: String, occurredAt: Long, deviceId: String? = null, cameraEventId: String? = null, resourceVersion: Long? = null) {
        val key = PREFIX + id
        if (db.appRuntimeStateDao().get(key) != null) return
        val payload = JSONObject().put("type", type).put("handle", handle).put("summary", summary)
            .put("device_id", deviceId).put("camera_event_id", cameraEventId).put("resource_version", resourceVersion).put("state", "pending").put("attempts", 0)
            .put("occurred_at", occurredAt)
        db.appRuntimeStateDao().insert(AppRuntimeState(key, payload.toString(), occurredAt))
    }

    suspend fun drain(context: Context, db: SmartHomeDatabase,
                      publish: (JSONObject) -> NotificationPublication = { item ->
                          EffectEmitter.emit(context, "com.dynamicworld.smarthome", item.getString("type"), item.getString("handle"),
                              item.getString("summary"), "world_event", item.optString("device_id").takeIf { it.isNotBlank() },
                              item.optString("camera_event_id").takeIf { it.isNotBlank() },
                              item.optLong("resource_version").takeIf { it > 0 })
                      }) = lifecycle.withLock { drainLocked(context, db, publish) }

    private suspend fun drainLocked(context: Context, db: SmartHomeDatabase,
                      publish: (JSONObject) -> NotificationPublication = { item ->
                          EffectEmitter.emit(context, "com.dynamicworld.smarthome", item.getString("type"), item.getString("handle"),
                              item.getString("summary"), "world_event", item.optString("device_id").takeIf { it.isNotBlank() },
                              item.optString("camera_event_id").takeIf { it.isNotBlank() },
                              item.optLong("resource_version").takeIf { it > 0 })
                      }) {
        db.appRuntimeStateDao().getAll().filter { it.key.startsWith(PREFIX) }.forEach { row ->
            db.withTransaction {
                val current = db.appRuntimeStateDao().get(row.key) ?: return@withTransaction
                val item = JSONObject(current.value)
                if (item.optString("state") != "pending") return@withTransaction
                val result = runCatching { publish(item) }.getOrDefault(NotificationPublication.RETRYABLE_FAILURE)
                item.put("attempts", item.optInt("attempts") + 1)
                when (result) {
                    NotificationPublication.PUBLISHED -> item.put("state", "published").put("published_at", System.currentTimeMillis())
                    NotificationPublication.SUPPRESSED -> item.put("state", "suppressed").put("reason", "notification_policy_or_permission")
                    NotificationPublication.RETRYABLE_FAILURE -> item.put("last_error", "publication_failed")
                }
                db.appRuntimeStateDao().insert(current.copy(value = item.toString(), updated_at = System.currentTimeMillis()))
            }
        }
    }
}
