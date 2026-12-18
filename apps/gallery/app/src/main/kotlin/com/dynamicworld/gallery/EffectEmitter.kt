package com.dynamicworld.gallery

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
    private const val CHANNEL = "gallery_updates"

    fun emit(
        context: Context,
        eventType: String,
        handle: String,
        summary: String,
        actor: String,
        eventId: String = "",
        eventTime: Long = System.currentTimeMillis(),
    ) {
        if (actor == "gui" || actor == "osa_app_adapter" || actor == "android_appfunctions") return
        publishOsNativeEvent(context, Intent("org.osnative.agent.action.APP_EVENT").apply {
            component = ComponentName(
                "org.osnative.agent",
                "org.osnative.agent.monitor.AppEventReceiver",
            )
            putExtra("event_id", eventId.ifBlank { "gallery_${eventType}_${handle}_$eventTime" })
            putExtra("event_type", eventType)
            putExtra("object_handle", handle)
        })
        runCatching {
            val manager = context.getSystemService(NotificationManager::class.java)
            if (Build.VERSION.SDK_INT >= 26) {
                manager.createNotificationChannel(NotificationChannel(CHANNEL, "Gallery updates", NotificationManager.IMPORTANCE_DEFAULT))
            }
            val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)
            val pending = launch?.let {
                PendingIntent.getActivity(context, 0, it, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            }
            manager.notify(
                handle.hashCode() and 0x7fffffff,
                NotificationCompat.Builder(context, CHANNEL)
                    .setSmallIcon(android.R.drawable.ic_menu_gallery)
                    .setContentTitle("Mosaic Gallery")
                    .setContentText(summary)
                    .setAutoCancel(true)
                    .apply { pending?.let(::setContentIntent) }
                    .build(),
            )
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
}
