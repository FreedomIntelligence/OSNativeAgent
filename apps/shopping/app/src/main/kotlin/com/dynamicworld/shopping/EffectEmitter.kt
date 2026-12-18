package com.dynamicworld.shopping

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.BroadcastOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat

object EffectEmitter {
    private const val CHANNEL_ID = "shopping_updates"

    fun emit(
        context: Context,
        effectType: String,
        objectHandle: String,
        summary: String,
        source: String,
        eventTime: Long = System.currentTimeMillis(),
        notificationTitle: String = summary,
        notificationText: String = notificationTitle,
        eventId: String = "",
    ) {
        if (source !in setOf("gui", "typed", "osa_app_adapter", "android_appfunctions") &&
            !source.startsWith("gui_") && !source.startsWith("typed_")) {
            publishOsNativeEvent(context, Intent("org.osnative.agent.action.APP_EVENT").apply {
                component = ComponentName(
                    "org.osnative.agent",
                    "org.osnative.agent.monitor.AppEventReceiver",
                )
                putExtra(
                    "event_id",
                    eventId.ifBlank { "shopping_${effectType}_${objectHandle}_${eventTime}" },
                )
                putExtra("event_type", effectType)
                putExtra("object_handle", objectHandle)
            })
        }
        // A local action already has an immediate UI result and a durable
        // domain receipt. Only exogenous changes should create a new OS wake.
        if (source == "gui" || source.startsWith("gui_") ||
            source == "typed" || source.startsWith("typed_") ||
            source == "osa_app_adapter" || source == "android_appfunctions") return
        try {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                manager.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        "Shopping Market updates",
                        NotificationManager.IMPORTANCE_DEFAULT,
                    )
                )
            }
            val contentIntent = launcherContentIntent(context)
            manager.notify(
                objectHandle.hashCode() and 0x7fffffff,
                NotificationCompat.Builder(context, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setContentTitle(notificationTitle)
                    .setContentText(notificationText)
                    .setAutoCancel(true)
                    .apply { if (contentIntent != null) setContentIntent(contentIntent) }
                    .build(),
            )
        } catch (_: Exception) {
        }
    }

    private fun publishOsNativeEvent(context: Context, intent: Intent) {
        if (Build.VERSION.SDK_INT >= 34) {
            context.sendBroadcast(
                intent,
                null,
                BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle(),
            )
        } else {
            context.sendBroadcast(intent)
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
