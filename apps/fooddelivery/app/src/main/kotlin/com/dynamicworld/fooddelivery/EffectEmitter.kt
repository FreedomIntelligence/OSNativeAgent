package com.dynamicworld.fooddelivery

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import androidx.core.app.NotificationCompat

/** The sole public observation path: an ordinary Android system notification. */
object EffectEmitter {
    const val CHANNEL_ID = "food_order_updates"

    fun emit(
        context: Context,
        effectType: String,
        objectHandle: String,
        summary: String,
        source: String,
        eventTime: Long = System.currentTimeMillis(),
    ) {
        // Locally initiated writes remain in the App database/outbox and are
        // verified through current UI state. Only external service/time/world
        // changes should create a new notification-driven activation.
        if (source == "gui" || source.startsWith("gui_") ||
            source == "typed" || source.startsWith("typed_")) return
        val notificationManager =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "Food order updates",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "Payment, preparation, delivery, price and availability updates"
            }
        )
        val launchIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)
        val contentIntent = launchIntent?.let {
            PendingIntent.getActivity(
                context,
                objectHandle.hashCode(),
                it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
        val title = when (effectType) {
            "menu_price_changed", "menu_stock_changed" -> "Menu update"
            else -> "Crave update"
        }
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(summary)
            .setStyle(NotificationCompat.BigTextStyle().bigText(summary))
            .setWhen(eventTime)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setAutoCancel(true)
            .apply { if (contentIntent != null) setContentIntent(contentIntent) }
            .build()
        // One Android-owned notification per real business object.
        notificationManager.notify(objectHandle.hashCode() and 0x7fffffff, notification)
    }
}
