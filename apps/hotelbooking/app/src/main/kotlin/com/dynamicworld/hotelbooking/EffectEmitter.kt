package com.dynamicworld.hotelbooking

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat

object EffectEmitter {
    private const val CHANNEL_ID = "hotel_updates"

    fun updatesEnabled(context: Context): Boolean {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        return manager.areNotificationsEnabled() &&
            manager.getNotificationChannel(CHANNEL_ID)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    fun cancelHotelAlert(context: Context, hotelId: Long) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.cancel("hotel_alert_$hotelId".hashCode() and 0x7fffffff)
    }

    fun emit(
        context: Context,
        packageName: String,
        effectType: String,
        objectHandle: String,
        summary: String,
        source: String,
        eventTime: Long = System.currentTimeMillis(),
    ) {
        if (isLocalInteraction(source)) return

        // External changes surface through Android's NotificationManager.
        postSystemNotification(
            context, packageName, effectType, objectHandle, summary, eventTime = eventTime)
    }

    private fun isLocalInteraction(source: String): Boolean =
        source == "gui" || source.startsWith("gui_") ||
            source == "typed" || source.startsWith("typed_")

    fun postTypedEvent(
        context: Context,
        sourceApp: String,
        eventType: String,
        objectHandle: String,
        summary: String,
        visibleText: String = eventType,
        payloadJson: String,
        eventTime: Long = System.currentTimeMillis(),
    ) {
        postSystemNotification(
            context = context,
            sourceApp = sourceApp,
            effectType = eventType,
            objectHandle = objectHandle,
            summary = summary,
            visibleText = visibleText,
            payloadJson = payloadJson,
            eventTime = eventTime,
        )
    }

    private fun postSystemNotification(
        context: Context,
        sourceApp: String,
        effectType: String,
        objectHandle: String,
        summary: String,
        visibleText: String = effectType,
        payloadJson: String = "",
        eventTime: Long = System.currentTimeMillis(),
    ) {
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    CHANNEL_ID, "App updates", NotificationManager.IMPORTANCE_DEFAULT
                )
                nm.createNotificationChannel(channel)
            }
            val contentIntent = launcherContentIntent(context)
            val title = when (effectType) {
                "booking_created", "booking_cancelled", "booking_status_changed" ->
                    "Hotel booking update"
                "price_drop", "hotel_changed", "inventory_changed", "hotel_market_changed" ->
                    "Hotel price and availability update"
                else -> "Hotel update"
            }
            // Domain events keep their typed identity internally while the
            // Android surface shows the natural business summary.
            val contentText = if (visibleText == effectType) summary else visibleText
            val notif = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title)
                .setContentText(contentText)
                .setStyle(NotificationCompat.BigTextStyle().bigText(contentText))
                .setWhen(eventTime)
                .setAutoCancel(true)
                .apply { if (contentIntent != null) setContentIntent(contentIntent) }
                .build()
            nm.notify((objectHandle.hashCode() and 0x7fffffff), notif)
        } catch (e: Exception) {
            // Notification is best-effort; never break the effect path.
            android.util.Log.e("EffectEmitter", "postSystemNotification failed", e)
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
