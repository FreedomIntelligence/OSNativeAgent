package com.dynamicworld.calendar

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat

object EffectEmitter {
    private const val CHANNEL_ID = "app_updates"

    fun emit(
        context: Context,
        packageName: String,
        effectType: String,
        objectHandle: String,
        summary: String,
        source: String,
        eventTime: Long,
    ) {
        // Locally initiated GUI/typed writes already expose an immediate UI
        // result and a durable domain receipt. Do not turn that same write into
        // a fresh OS callback; reserve notifications for external/world/time
        // changes that can legitimately reactivate an Agent.
        if (isLocalInteraction(source)) return

        // External and time-driven changes surface through Android itself.
        postSystemNotification(context, packageName, effectType, objectHandle, summary, eventTime)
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
        eventTime: Long,
    ) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "App updates", NotificationManager.IMPORTANCE_DEFAULT
            )
            nm.createNotificationChannel(channel)
        }
        val contentIntent = launcherContentIntent(context)
        val notif = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(summary)            // redacted-safe summary, no raw PII
            .setContentText(summary)
            .setWhen(eventTime)
            .setAutoCancel(true)
            .apply { if (contentIntent != null) setContentIntent(contentIntent) }
            .build()
        nm.notify((objectHandle.hashCode() and 0x7fffffff), notif)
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
