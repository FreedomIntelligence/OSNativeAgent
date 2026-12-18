package com.dynamicworld.smarthome

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.core.app.NotificationCompat

enum class NotificationPublication { PUBLISHED, SUPPRESSED, RETRYABLE_FAILURE }

object EffectEmitter {
    private const val CHANNEL_ID = "app_updates"

    fun emit(
        context: Context,
        packageName: String,
        effectType: String,
        objectHandle: String,
        summary: String,
        source: String,
        deviceId: String? = null,
        cameraEventId: String? = null,
        resourceVersion: Long? = null,
    ): NotificationPublication {
        if (isLocalInteraction(source) && effectType !in setOf("device_state_changed", "safety_alert_resolved")) return NotificationPublication.SUPPRESSED

        // External changes surface through Android's NotificationManager.
        return postSystemNotification(context, packageName, effectType, objectHandle, summary, deviceId, cameraEventId, resourceVersion)
    }

    private fun isLocalInteraction(source: String): Boolean =
        source == "gui" || source.startsWith("gui_") ||
            source == "typed" || source.startsWith("typed_")

    private fun postSystemNotification(
        context: Context,
        sourceApp: String,
        effectType: String,
        objectHandle: String,
        summary: String,
        deviceId: String?,
        cameraEventId: String?,
        resourceVersion: Long?,
    ): NotificationPublication {
        return try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val routine = effectType in setOf("device_state_changed", "safety_alert_resolved", "user_resolved")
            val channelId = if (routine) "device_state_updates" else CHANNEL_ID
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    channelId, if (routine) "Device state updates" else "Home alerts",
                    if (routine) NotificationManager.IMPORTANCE_LOW else NotificationManager.IMPORTANCE_DEFAULT
                )
                nm.createNotificationChannel(channel)
            }
            if (!nm.areNotificationsEnabled() || nm.getNotificationChannel(channelId)?.importance == NotificationManager.IMPORTANCE_NONE) {
                return NotificationPublication.SUPPRESSED
            }
            val contentIntent = if (deviceId == null) launcherContentIntent(context) else PendingIntent.getActivity(
                context, (cameraEventId ?: deviceId).hashCode(),
                Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                    data = android.net.Uri.Builder().scheme("smarthome").authority("device")
                        .appendPath(deviceId).apply { if (cameraEventId != null) appendQueryParameter("event", cameraEventId) }.build()
                }, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notif = NotificationCompat.Builder(context, channelId)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(summary)            // redacted-safe summary, no raw PII
                .setContentText(summary)
                .setAutoCancel(true)
                .setOnlyAlertOnce(routine)
                .addExtras(Bundle().apply {
                    putString("com.dynamicworld.entity_id", deviceId ?: objectHandle)
                    putString("com.dynamicworld.change_type", effectType)
                    resourceVersion?.let { putLong("com.dynamicworld.resource_version", it) }
                })
                .apply { if (contentIntent != null) setContentIntent(contentIntent) }
                .build()
            nm.notify(((cameraEventId ?: objectHandle).hashCode() and 0x7fffffff), notif)
            NotificationPublication.PUBLISHED
        } catch (e: Exception) {
            // Notification is best-effort; never break the effect path.
            android.util.Log.e("EffectEmitter", "postSystemNotification failed", e)
            NotificationPublication.RETRYABLE_FAILURE
        }
    }

    private fun launcherContentIntent(context: Context): PendingIntent? =
        context.packageManager.getLaunchIntentForPackage(context.packageName)?.let { launchIntent ->
            PendingIntent.getActivity(
                context,
                0,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
}
