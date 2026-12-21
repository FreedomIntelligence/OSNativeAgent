package com.dynamicworld.email.world

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.dynamicworld.email.MainActivity
import com.dynamicworld.email.R
import org.json.JSONObject

object EmailNotifications {
    fun handle(context: Context, event: JSONObject, receipt: JSONObject) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("mail", "New mail", NotificationManager.IMPORTANCE_DEFAULT))
        val type = event.optString("type", event.optString("action"))
        val message = receipt.optJSONObject("message") ?: JSONObject()
        val id = message.optString("id", receipt.optString("deletedMessageId"))
        if (type == "delete_message") { manager.cancel("email:$id", id.hashCode() and Int.MAX_VALUE); return }
        if (!receipt.has("notification") || ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val intent = Intent(context, MainActivity::class.java).putExtra("messageId", id)
        val pending = PendingIntent.getActivity(context, id.hashCode(), intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = receipt.getJSONObject("notification")
        val tag = notification.optString("tag", "email:$id")
        manager.notify(tag, id.hashCode() and Int.MAX_VALUE, NotificationCompat.Builder(context, "mail")
            .setSmallIcon(R.drawable.ic_email).setContentTitle(notification.optString("title").ifBlank { "New email" })
            .setContentText(notification.optString("text").ifBlank { "Open to read" }).setContentIntent(pending).setAutoCancel(true).build())
    }
}
