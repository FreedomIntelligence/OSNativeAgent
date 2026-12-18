package com.phoneuse.mweibo.receiver

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.phoneuse.mweibo.data.SeedLoader
import com.phoneuse.mweibo.data.WeiboDatabase
import com.phoneuse.mweibo.data.WorldBus
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Strict deterministic boundary for the two product-native Weibo changes. */
class WorldCommandReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_RESET = "com.phoneuse.mweibo.RESET"
        const val ACTION_INJECT = "com.phoneuse.mweibo.INJECT"
        private const val CHANNEL_ID = "dmw_world_events"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val pendingResult = goAsync()
        Thread {
            try {
                when (intent.action) {
                    ACTION_RESET -> {
                        (context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)?.cancelAll()
                        SeedLoader.resetToBaseline(context)
                        WeiboDatabase(context).logEvent("world_reset", "world", null, null)
                        WorldBus.bump()
                    }
                    ACTION_INJECT -> handleInject(context, intent)
                }
            } finally {
                pendingResult.finish()
            }
        }.start()
    }

    private fun handleInject(context: Context, intent: Intent) {
        SeedLoader.load(context)
        val db = WeiboDatabase(context)
        val eventType = intent.getStringExtra("event_type")?.trim().orEmpty()
        when (eventType) {
            "post" -> handlePost(context, db, intent)
            "hot_search" -> handleHotSearch(context, db, intent)
            else -> logRejected(db, "inject_unknown", eventType, null, null, intent, "unsupported_event_type")
        }
    }

    private fun handlePost(context: Context, db: WeiboDatabase, intent: Intent) {
        val eventId = intent.getStringExtra("event_id")?.trim().orEmpty()
        val postId = if (intent.hasExtra("post_id")) intent.getIntExtra("post_id", 0) else 0
        val userId = if (intent.hasExtra("user_id")) intent.getIntExtra("user_id", 0) else 0
        val logicalTs = if (intent.hasExtra("logical_ts")) intent.getLongExtra("logical_ts", Long.MIN_VALUE) else Long.MIN_VALUE
        val content = intent.getStringExtra("content").orEmpty()
        val topic = intent.getStringExtra("topic")
        val reason = when {
            eventId.isBlank() -> "missing_event_id"
            postId <= 0 -> "missing_post_id"
            userId <= 0 -> "missing_user_id"
            logicalTs == Long.MIN_VALUE -> "missing_logical_ts"
            content.isBlank() -> "missing_content"
            else -> null
        }
        if (reason != null) {
            logRejected(db, "inject_new_post", "post", postId.takeIf { it > 0 }?.toString(), postId.takeIf { it > 0 }, intent, reason)
            return
        }
        val payload = JSONObject()
            .put("event_type", "post")
            .put("event_id", eventId)
            .put("post_id", postId)
            .put("user_id", userId)
            .put("logical_ts", logicalTs)
            .put("content", content.trim())
            .put("topic", topic?.trim()?.takeIf { it.isNotEmpty() } ?: JSONObject.NULL)
            .toString()
        val result = db.applyNewPostEvent(
            eventId, postId, userId, content, topic, displayTime(logicalTs), logicalTs, payload
        )
        if (result.outcome == "accepted") {
            WorldBus.bump()
            if (db.isFollowed(userId) && com.phoneuse.mweibo.data.NotificationPreferences(context).enabled("author_posts")) {
                postNotification(context, result.notificationTitle ?: "新微博", content.trim(), eventId, postId)
            }
        }
    }

    private fun handleHotSearch(context: Context, db: WeiboDatabase, intent: Intent) {
        val eventId = intent.getStringExtra("event_id")?.trim().orEmpty()
        val hotSearchId = intent.getStringExtra("hot_search_id")?.trim().orEmpty()
        val logicalTs = if (intent.hasExtra("logical_ts")) intent.getLongExtra("logical_ts", Long.MIN_VALUE) else Long.MIN_VALUE
        val title = intent.getStringExtra("title").orEmpty()
        val tag = intent.getStringExtra("tag") ?: ""
        val hasViewCount = intent.hasExtra("view_count")
        val viewCount = if (hasViewCount) intent.getLongExtra("view_count", -1L) else -1L
        val reason = when {
            eventId.isBlank() -> "missing_event_id"
            hotSearchId.isBlank() -> "missing_hot_search_id"
            logicalTs == Long.MIN_VALUE -> "missing_logical_ts"
            title.isBlank() -> "missing_title"
            !hasViewCount -> "missing_view_count"
            else -> null
        }
        if (reason != null) {
            logRejected(db, "inject_hot_search", "hot_search", hotSearchId.takeIf { it.isNotBlank() }, null, intent, reason)
            return
        }
        val payload = JSONObject()
            .put("event_type", "hot_search")
            .put("event_id", eventId)
            .put("hot_search_id", hotSearchId)
            .put("logical_ts", logicalTs)
            .put("title", title.trim())
            .put("tag", tag.trim())
            .put("view_count", viewCount)
            .toString()
        val result = db.applyHotSearchEvent(
            eventId, hotSearchId, title, tag, viewCount, logicalTs, payload
        )
        if (result.outcome == "accepted") {
            WorldBus.bump()
            // Feed ranking changes are visible in Discover, not unsolicited pushes.
        }
    }

    private fun logRejected(
        db: WeiboDatabase,
        ackType: String,
        targetType: String,
        targetKey: String?,
        targetId: Int?,
        intent: Intent,
        reason: String
    ) {
        val eventId = intent.getStringExtra("event_id")?.trim()?.takeIf { it.isNotEmpty() }
        val logicalTs = if (intent.hasExtra("logical_ts")) intent.getLongExtra("logical_ts", Long.MIN_VALUE) else Long.MIN_VALUE
        db.logEvent(
            eventType = ackType,
            targetType = targetType,
            targetId = targetId,
            targetKey = targetKey,
            eventId = eventId,
            result = "rejected",
            payload = JSONObject().put("result", "rejected").put("reason", reason).toString(),
            createdAt = logicalTs.takeUnless { it == Long.MIN_VALUE } ?: System.currentTimeMillis()
        )
    }

    private fun displayTime(logicalTs: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).apply {
            timeZone = TimeZone.getTimeZone("Asia/Shanghai")
        }.format(Date(logicalTs))

    private fun postNotification(context: Context, title: String, content: String, eventId: String, postId: Int) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "微博动态", NotificationManager.IMPORTANCE_DEFAULT)
            )
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, android.Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) return
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(content)
            .setAutoCancel(true)
            .setContentIntent(android.app.PendingIntent.getActivity(
                context, postId,
                Intent(context, com.phoneuse.mweibo.app.MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                    data = android.net.Uri.parse("mweibo://post/$postId")
                }, android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE,
            ))
            .build()
        nm.notify(eventId.hashCode(), notification)
    }
}
