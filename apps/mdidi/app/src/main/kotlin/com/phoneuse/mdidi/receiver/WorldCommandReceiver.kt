package com.phoneuse.mdidi.receiver

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.phoneuse.mdidi.data.AppDatabase
import com.phoneuse.mdidi.data.PickupEtaNotice
import com.phoneuse.mdidi.data.SeedLoader
import com.phoneuse.mdidi.data.WorldBus
import org.json.JSONObject

/** Deterministic world-control boundary for ride state and driver location. */
class WorldCommandReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_RESET = "com.phoneuse.mdidi.RESET"
        const val ACTION_INJECT = "com.phoneuse.mdidi.INJECT"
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
                        AppDatabase(context).logEvent("world_reset", "world")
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
        val db = AppDatabase(context)
        val eventType = intent.getStringExtra("event_type")?.trim().orEmpty()
        val eventId = intent.getStringExtra("event_id")?.trim().orEmpty()
        val orderId = if (intent.hasExtra("order_id")) intent.getIntExtra("order_id", 0) else 0
        val logicalTs = if (intent.hasExtra("logical_ts")) {
            intent.getLongExtra("logical_ts", Long.MIN_VALUE)
        } else {
            Long.MIN_VALUE
        }
        val logType = when (eventType) {
            "order_status" -> "inject_order_status"
            "driver_location" -> "inject_driver_location"
            else -> "inject_rejected"
        }
        val commonReason = when {
            eventId.isBlank() -> "missing_event_id"
            eventType !in setOf("order_status", "driver_location") -> "unsupported_event_type"
            orderId <= 0 -> "missing_order_id"
            logicalTs == Long.MIN_VALUE -> "missing_logical_ts"
            else -> null
        }
        if (commonReason != null) {
            logRejected(db, logType, eventId, orderId, logicalTs, commonReason)
            return
        }
        when (eventType) {
            "order_status" -> handleOrderStatus(context, db, intent, eventId, orderId, logicalTs)
            "driver_location" -> handleDriverLocation(context, db, intent, eventId, orderId, logicalTs)
        }
    }

    private fun handleOrderStatus(
        context: Context,
        db: AppDatabase,
        intent: Intent,
        eventId: String,
        orderId: Int,
        logicalTs: Long
    ) {
        val status = intent.getStringExtra("status")?.trim().orEmpty()
        if (status.isBlank()) {
            logRejected(db, "inject_order_status", eventId, orderId, logicalTs, "missing_status")
            return
        }
        val driverName = intent.getStringExtra("driver_name")
        val carNumber = intent.getStringExtra("car_number")
        val payload = JSONObject()
            .put("event_type", "order_status")
            .put("event_id", eventId)
            .put("order_id", orderId)
            .put("logical_ts", logicalTs)
            .put("status", status)
            .put("driver_name", driverName ?: JSONObject.NULL)
            .put("car_number", carNumber ?: JSONObject.NULL)
            .toString()
        val result = db.applyOrderStatusEvent(
            eventId, orderId, status, driverName, carNumber, logicalTs, payload
        )
        if (result.outcome == "accepted") {
            WorldBus.bump()
            postNotification(
                context,
                "行程状态更新",
                "订单 #$orderId：${result.order?.status ?: status}",
                eventId, orderId
            )
        }
    }

    private fun handleDriverLocation(
        context: Context,
        db: AppDatabase,
        intent: Intent,
        eventId: String,
        orderId: Int,
        logicalTs: Long
    ) {
        val latitude = intent.getStringExtra("latitude")?.toDoubleOrNull()
        val longitude = intent.getStringExtra("longitude")?.toDoubleOrNull()
        val routeProgress = if (intent.hasExtra("route_progress")) {
            intent.getIntExtra("route_progress", -1)
        } else {
            -1
        }
        val etaMinutes = if (intent.hasExtra("eta_minutes")) {
            intent.getIntExtra("eta_minutes", -1)
        } else {
            -1
        }
        val reason = when {
            latitude == null -> "missing_or_invalid_latitude"
            longitude == null -> "missing_or_invalid_longitude"
            routeProgress < 0 -> "missing_route_progress"
            etaMinutes < 0 -> "missing_eta_minutes"
            else -> null
        }
        if (reason != null) {
            logRejected(db, "inject_driver_location", eventId, orderId, logicalTs, reason)
            return
        }
        val acceptedLatitude = requireNotNull(latitude)
        val acceptedLongitude = requireNotNull(longitude)
        val payload = JSONObject()
            .put("event_type", "driver_location")
            .put("event_id", eventId)
            .put("order_id", orderId)
            .put("logical_ts", logicalTs)
            .put("latitude", acceptedLatitude)
            .put("longitude", acceptedLongitude)
            .put("route_progress", routeProgress)
            .put("eta_minutes", etaMinutes)
            .toString()
        val previous = db.getRideOrder(orderId)
        val result = db.applyDriverLocationEvent(
            eventId,
            orderId,
            acceptedLatitude,
            acceptedLongitude,
            routeProgress,
            etaMinutes,
            logicalTs,
            payload
        )
        if (result.outcome == "accepted") {
            WorldBus.bump()
            result.order?.let { order ->
                PickupEtaNotice.content(orderId, order.status, previous?.etaMinutes, etaMinutes)?.let { content ->
                    postNotification(context, "接驾时间更新", content, eventId, orderId)
                }
            }
        }
    }

    private fun logRejected(
        db: AppDatabase,
        logType: String,
        eventId: String,
        orderId: Int,
        logicalTs: Long,
        reason: String
    ) {
        val timestamp = logicalTs.takeUnless { it == Long.MIN_VALUE } ?: System.currentTimeMillis()
        val payload = JSONObject()
            .put("result", "rejected")
            .put("reason", reason)
            .toString()
        db.logEvent(
            eventType = logType,
            targetType = "order",
            targetId = orderId.takeIf { it > 0 },
            payload = payload,
            eventId = eventId.takeIf { it.isNotBlank() },
            result = "rejected",
            createdAt = timestamp
        )
    }

    private fun postNotification(context: Context, title: String, content: String, eventId: String, orderId: Int) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "行程更新", NotificationManager.IMPORTANCE_DEFAULT)
            )
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, android.Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) return
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(content)
            .setAutoCancel(true)
            .setContentIntent(android.app.PendingIntent.getActivity(
                context, orderId,
                Intent(context, com.phoneuse.mdidi.app.MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                    data = android.net.Uri.parse("mdidi://order/$orderId")
                }, android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE,
            ))
            .build()
        nm.notify(eventId.hashCode(), notification)
    }
}
