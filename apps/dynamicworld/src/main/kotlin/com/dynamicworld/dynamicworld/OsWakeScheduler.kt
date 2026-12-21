package com.dynamicworld.dynamicworld

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent

/** Schedules an ordinary Android alarm so app state can advance while its UI is closed. */
object OsWakeScheduler {
    fun schedule(
        context: Context,
        action: String,
        receiverClassName: String,
        triggerAtMillis: Long?,
        requestCode: Int,
    ) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(action).apply {
            component = ComponentName(context.packageName, receiverClassName)
        }
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        alarmManager.cancel(pendingIntent)
        if (triggerAtMillis != null) {
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                triggerAtMillis.coerceAtLeast(System.currentTimeMillis() + 1_000L),
                pendingIntent,
            )
        }
    }
}
