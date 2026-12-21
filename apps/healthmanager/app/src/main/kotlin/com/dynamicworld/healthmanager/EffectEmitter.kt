package com.dynamicworld.healthmanager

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
        effectType: String,
        objectHandle: String,
        summary: String,
        source: String,
        attention: Boolean = false,
    ): NotificationPublication {
        if (isLocalInteraction(source) && effectType !in setOf(
                "vital_logged", "vital_corrected", "vital_deleted", "medication_supply_updated",
                "medication_dose_recorded", "wearable_sync_success", "wearable_sync_changed")) return NotificationPublication.SUPPRESSED

        // External changes surface through Android's NotificationManager.
        return postSystemNotification(context, "com.dynamicworld.healthmanager", effectType, objectHandle, summary, attention)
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
        attention: Boolean,
    ): NotificationPublication {
        return try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val routine = !attention && (effectType.startsWith("vital_") || effectType.startsWith("wearable_") ||
                effectType in setOf("medication_supply_changed", "medication_supply_updated", "medication_dose_recorded"))
            val channelId = if (routine) "health_data_updates" else CHANNEL_ID
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    channelId, if (routine) "Health data updates" else "Health reminders",
                    if (routine) NotificationManager.IMPORTANCE_LOW else NotificationManager.IMPORTANCE_DEFAULT
                )
                nm.createNotificationChannel(channel)
            }
            if (!nm.areNotificationsEnabled() || nm.getNotificationChannel(channelId)?.importance == NotificationManager.IMPORTANCE_NONE) {
                return NotificationPublication.SUPPRESSED
            }
            val contentIntent = launcherContentIntent(context)
            val notif = NotificationCompat.Builder(context, channelId)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(summary)            // redacted-safe summary, no raw PII
                .setContentText(summary)
                .setAutoCancel(true)
                .setOnlyAlertOnce(routine)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .addExtras(Bundle().apply {
                    putString("com.dynamicworld.entity_id", objectHandle)
                    putString("com.dynamicworld.change_type", effectType)
                })
                .apply { if (contentIntent != null) setContentIntent(contentIntent) }
                .build()
            nm.notify((objectHandle.hashCode() and 0x7fffffff), notif)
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
