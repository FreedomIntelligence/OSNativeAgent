package com.dynamicworld.sms

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.BroadcastOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat

object EffectEmitter {
    private const val EFFECT_CHANNEL_ID = "message_updates"
    private const val MESSAGE_CHANNEL_ID = "messages"

    fun emit(
        context: Context,
        packageName: String,
        effectType: String,
        objectHandle: String,
        summary: String,
        source: String,
        visibleText: String = summary,
    ) {
        val ts = System.currentTimeMillis()
        if (isLocalInteraction(source)) return

        publishOsNativeEvent(context, effectType, "$effectType:$ts", objectHandle)

        // External message changes surface through Android itself.
        postSystemNotification(context, objectHandle, summary, visibleText,
            EFFECT_CHANNEL_ID, "App updates")
    }

    private fun isLocalInteraction(source: String): Boolean =
        source == "gui" || source.startsWith("gui_") ||
            source == "typed" || source.startsWith("typed_") ||
            source == "osa_app_adapter" || source == "android_appfunctions"

    /** Surface an externally-arriving message through Android only. */
    fun postIncomingMessage(
        context: Context,
        notificationKey: String,
        title: String,
        body: String,
        eventTime: Long = System.currentTimeMillis(),
        address: String? = null,
    ) {
        publishOsNativeEvent(context, "message.received", "message.received:$eventTime", notificationKey)
        postSystemNotification(context, notificationKey, title, body,
            MESSAGE_CHANNEL_ID, "Messages", eventTime, failOnError = true,
            contentIntent = address?.takeIf { it.isNotBlank() }?.let { incomingMessageContentIntent(context, it) })
    }

    private fun publishOsNativeEvent(
        context: Context,
        eventType: String,
        eventId: String,
        objectHandle: String,
    ) {
        val intent = Intent("org.osnative.agent.action.APP_EVENT").apply {
                component = ComponentName(
                    "org.osnative.agent",
                    "org.osnative.agent.monitor.AppEventReceiver",
                )
                putExtra("event_type", eventType)
                putExtra("event_id", eventId)
                putExtra("object_handle", objectHandle.take(160))
            }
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

    private fun postSystemNotification(
        context: Context,
        objectHandle: String,
        summary: String,
        visibleText: String,
        channelId: String,
        channelName: String,
        eventTime: Long = System.currentTimeMillis(),
        failOnError: Boolean = false,
        contentIntent: PendingIntent? = null,
    ) {
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    channelId, channelName, NotificationManager.IMPORTANCE_DEFAULT
                )
                nm.createNotificationChannel(channel)
            }
            val openIntent = contentIntent ?: launcherContentIntent(context)
            val notif = NotificationCompat.Builder(context, channelId)
                .setSmallIcon(android.R.drawable.ic_dialog_email)
                .setContentTitle(summary)
                .setContentText(visibleText)
                .setStyle(NotificationCompat.BigTextStyle().bigText(visibleText))
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setWhen(eventTime)
                .setAutoCancel(true)
                .apply { if (openIntent != null) setContentIntent(openIntent) }
                .build()
            nm.notify((objectHandle.hashCode() and 0x7fffffff), notif)
        } catch (e: Exception) {
            if (failOnError) throw e
            android.util.Log.e("EffectEmitter", "postSystemNotification failed", e)
        }
    }

    internal fun incomingMessageContentIntent(context: Context, address: String): PendingIntent {
        val intent = Intent(Intent.ACTION_SENDTO, Uri.fromParts("smsto", address, null), context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return PendingIntent.getActivity(context, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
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
