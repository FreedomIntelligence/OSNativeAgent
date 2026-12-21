package com.phoneuse.mqq.receiver

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.phoneuse.mqq.data.QQDatabase
import com.phoneuse.mqq.data.NotificationPreferences
import com.phoneuse.mqq.data.SeedLoader
import com.phoneuse.mqq.data.WorldBus
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Deterministic incoming-message boundary. */
class WorldCommandReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_RESET = "com.phoneuse.mqq.RESET"
        const val ACTION_INJECT = "com.phoneuse.mqq.INJECT"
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
                        QQDatabase(context).logEvent("world_reset", "world")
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
        val db = QQDatabase(context)
        val eventType = intent.getStringExtra("event_type")?.trim().orEmpty()
        val eventId = intent.getStringExtra("event_id")?.trim().orEmpty()
        val conversationId = if (intent.hasExtra("conversation_id")) {
            intent.getIntExtra("conversation_id", 0)
        } else {
            0
        }
        val senderId = if (intent.hasExtra("sender_id")) intent.getIntExtra("sender_id", 0) else 0
        val logicalTs = if (intent.hasExtra("logical_ts")) {
            intent.getLongExtra("logical_ts", Long.MIN_VALUE)
        } else {
            Long.MIN_VALUE
        }
        val content = intent.getStringExtra("content").orEmpty()
        val senderName = intent.getStringExtra("sender_name")
        val reason = when {
            eventType != "incoming_message" -> "unsupported_event_type"
            eventId.isBlank() -> "missing_event_id"
            conversationId <= 0 -> "missing_conversation_id"
            senderId <= 0 -> "missing_sender_id"
            logicalTs == Long.MIN_VALUE -> "missing_logical_ts"
            content.isBlank() -> "missing_content"
            else -> null
        }
        if (reason != null) {
            logRejected(db, eventId, conversationId, logicalTs, reason)
            return
        }

        val payload = JSONObject()
            .put("event_type", "incoming_message")
            .put("event_id", eventId)
            .put("conversation_id", conversationId)
            .put("sender_id", senderId)
            .put("logical_ts", logicalTs)
            .put("content", content.trim())
            .put("sender_name", senderName ?: JSONObject.NULL)
            .toString()
        val result = db.applyIncomingMessageEvent(
            eventId = eventId,
            conversationId = conversationId,
            senderId = senderId,
            requestedSenderName = senderName,
            content = content,
            displayTime = displayTime(logicalTs),
            logicalTs = logicalTs,
            payload = payload
        )
        if (result.outcome == "accepted") {
            WorldBus.bump()
            val preferences = NotificationPreferences(context)
            if (preferences.allows(db.isConversationMuted(conversationId))) {
                postNotification(context, preferences.title(result.senderName ?: "新消息"), preferences.body(content.trim()), eventId, conversationId)
            }
        }
    }

    private fun displayTime(logicalTs: Long): String =
        SimpleDateFormat("HH:mm", Locale.CHINA).apply {
            timeZone = TimeZone.getTimeZone("Asia/Shanghai")
        }.format(Date(logicalTs))

    private fun logRejected(
        db: QQDatabase,
        eventId: String,
        conversationId: Int,
        logicalTs: Long,
        reason: String
    ) {
        db.logEvent(
            eventType = "inject_incoming_message",
            targetType = "conversation",
            targetId = conversationId.takeIf { it > 0 },
            payload = JSONObject().put("result", "rejected").put("reason", reason).toString(),
            eventId = eventId.takeIf { it.isNotBlank() },
            result = "rejected",
            createdAt = logicalTs.takeUnless { it == Long.MIN_VALUE } ?: System.currentTimeMillis()
        )
    }

    private fun postNotification(context: Context, title: String, content: String, eventId: String, conversationId: Int) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "消息", NotificationManager.IMPORTANCE_DEFAULT)
            )
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, android.Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) return
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_email)
            .setContentTitle(title)
            .setContentText(content)
            .setAutoCancel(true)
            .setContentIntent(android.app.PendingIntent.getActivity(
                context, conversationId,
                Intent(context, com.phoneuse.mqq.app.MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                    data = android.net.Uri.parse("mqq://chat/$conversationId")
                }, android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE,
            ))
            .build()
        nm.notify(eventId.hashCode(), notification)
    }
}
