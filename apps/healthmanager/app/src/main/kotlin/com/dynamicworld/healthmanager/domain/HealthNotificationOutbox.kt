package com.dynamicworld.healthmanager.domain

import android.content.Context
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import androidx.room.withTransaction
import com.dynamicworld.healthmanager.EffectEmitter
import com.dynamicworld.healthmanager.NotificationPublication
import com.dynamicworld.healthmanager.database.AppRuntimeState
import com.dynamicworld.healthmanager.database.HealthDatabase
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/** Durable publication, separate from system-receiver delivery evidence. */
object HealthNotificationOutbox {
    private const val PREFIX = "notification_outbox:"
    private val lifecycle = Mutex()

    suspend fun <T> duringReset(block: suspend () -> T): T = lifecycle.withLock { block() }

    /** A job cannot observe the pre-commit queue while this mutex is held. */
    suspend fun <T> commit(context: Context, registerRecovery: (Context) -> Unit = ::ensureRecovery,
                           block: suspend () -> T): T = lifecycle.withLock {
        registerRecovery(context)
        block()
    }

    private fun ensureRecovery(context: Context) {
        val scheduler = requireNotNull(context.getSystemService(JobScheduler::class.java))
        val job = JobInfo.Builder(0x4f534e50, ComponentName(context, HealthNotificationJobService::class.java))
            .setPersisted(true).setMinimumLatency(1_000L)
            .setBackoffCriteria(30_000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL).build()
        check(scheduler.schedule(job) == JobScheduler.RESULT_SUCCESS) { "cannot schedule notification recovery" }
    }

    suspend fun runScheduled(context: Context, db: HealthDatabase, finished: (Boolean) -> Unit) = lifecycle.withLock {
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

    suspend fun enqueue(db: HealthDatabase, id: String, type: String, handle: String,
                        summary: String, occurredAt: Long, attention: Boolean = false) {
        val key = PREFIX + id
        if (db.appRuntimeStateDao().get(key) != null) return
        val payload = JSONObject().put("type", type).put("handle", handle).put("summary", summary)
            .put("attention", attention).put("state", "pending").put("attempts", 0)
            .put("occurred_at", occurredAt)
        db.appRuntimeStateDao().insert(AppRuntimeState(key, payload.toString(), occurredAt))
    }

    suspend fun drain(context: Context, db: HealthDatabase,
                      publish: (JSONObject) -> NotificationPublication = { item ->
                          EffectEmitter.emit(context, item.getString("type"), item.getString("handle"),
                              item.getString("summary"), "world_event", item.optBoolean("attention"))
                      }) = lifecycle.withLock { drainLocked(context, db, publish) }

    private suspend fun drainLocked(context: Context, db: HealthDatabase,
                      publish: (JSONObject) -> NotificationPublication = { item ->
                          EffectEmitter.emit(context, item.getString("type"), item.getString("handle"),
                              item.getString("summary"), "world_event", item.optBoolean("attention"))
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
