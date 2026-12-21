package org.osnative.alarm.ringing

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.widget.Toast
import org.osnative.alarm.R
import org.osnative.alarm.data.AlarmRecord
import org.osnative.alarm.domain.AlarmDomainService
import org.osnative.alarm.domain.AlarmRingingSession
import org.osnative.alarm.ui.RingingActivity
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class AlarmRingingService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private var ringtone: Ringtone? = null
    private var vibrator: Vibrator? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var activeSession: AlarmRingingSession? = null
    private val domain by lazy { AlarmDomainService(applicationContext) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: return START_NOT_STICKY
        val entityId = intent.getStringExtra(EXTRA_ENTITY_ID) ?: return START_NOT_STICKY
        val sessionId = intent.getStringExtra(EXTRA_SESSION_ID)
        if (sessionId == null || domain.ringingSession(entityId, sessionId) == null) {
            if (activeSession?.id == sessionId) stopRinging()
            else if (activeSession == null) stopSelf(startId)
            return START_NOT_STICKY
        }
        when (action) {
            ACTION_START -> startRinging(entityId, sessionId)
            ACTION_DISMISS -> {
                runCatching { domain.dismissRinging(entityId, sessionId) }
                    .onSuccess { stopRinging() }
            }
            ACTION_SNOOZE -> {
                runCatching { domain.snooze(entityId, sessionId) }
                    .onSuccess { stopRinging() }
                    .onFailure { error -> Toast.makeText(this, error.message ?: "Cannot snooze this alarm", Toast.LENGTH_LONG).show() }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        activeSession?.let { domain.endRingingSession(it.entityId, it.id) }
        activeSession = null
        releaseOutputs()
        super.onDestroy()
    }

    private fun startRinging(entityId: String, sessionId: String) {
        val session = domain.ringingSession(entityId, sessionId) ?: return
        if (activeSession?.id == session.id) return
        val record = domain.get(entityId) ?: run {
            stopSelf()
            return
        }
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            stopSelf()
            return
        }
        val maximum = minOf(session.endsAtWall - System.currentTimeMillis(), session.endsAtElapsed - SystemClock.elapsedRealtime())
        if (maximum <= 0L) { stopSelf(); return }
        activeSession?.let {
            domain.endRingingSession(it.entityId, it.id)
            getSystemService(NotificationManager::class.java).cancel(notificationId(it.entityId))
        }
        releaseOutputs()
        activeSession = session
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.alarm_channel_name), NotificationManager.IMPORTANCE_HIGH).apply {
                description = getString(R.string.alarm_channel_description)
                setSound(null, null)
                enableVibration(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            },
        )
        startForeground(notificationId(entityId), notification(record, session))

        val alarmUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        ringtone = RingtoneManager.getRingtone(this, alarmUri)?.apply {
            audioAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            isLooping = true
            play()
        }
        vibrator = getSystemService(Vibrator::class.java)?.also {
            if (it.hasVibrator()) it.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 500, 500), 0))
        }
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OSAlarm:ringing:$entityId")
            .apply { acquire(maximum + 30_000L) }
        handler.removeCallbacksAndMessages(null)
        handler.postDelayed(object : Runnable {
            override fun run() {
                if (domain.ringingSession(entityId, sessionId) == null) stopRinging()
                else handler.postDelayed(this, minOf(500L, session.endsAtElapsed - SystemClock.elapsedRealtime()).coerceAtLeast(1L))
            }
        }, minOf(500L, maximum))
    }

    private fun notification(record: AlarmRecord, session: AlarmRingingSession): Notification {
        val open = PendingIntent.getActivity(
            this,
            record.entityId.hashCode(),
            Intent(this, RingingActivity::class.java)
                .putExtra(EXTRA_ENTITY_ID, record.entityId)
                .putExtra(EXTRA_SESSION_ID, session.id)
                .setData(sessionUri(record.entityId, session.id, "open"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val dismiss = PendingIntent.getService(
            this,
            (record.entityId + ACTION_DISMISS).hashCode(),
            intent(this, ACTION_DISMISS, record.entityId, session.id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val snooze = PendingIntent.getService(
            this,
            (record.entityId + ACTION_SNOOZE).hashCode(),
            intent(this, ACTION_SNOOZE, record.entityId, session.id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle(record.alarmTitle.ifBlank { "闹钟" })
            .setContentText("${TIME.format(Instant.now().atZone(ZoneId.systemDefault()))} · OS Alarm")
            .setCategory(Notification.CATEGORY_ALARM)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setPriority(Notification.PRIORITY_MAX)
            .setOngoing(true)
            .setAutoCancel(false)
            .setContentIntent(open)
            .setFullScreenIntent(open, true)
            .apply {
                if (record.alarmSnoozeUsed < record.alarmSnoozeTotal.toInt())
                    addAction(Notification.Action.Builder(null, "Snooze", snooze).build())
            }
            .addAction(Notification.Action.Builder(null, "Dismiss", dismiss).build())
            .build()
    }

    private fun stopRinging() {
        releaseOutputs()
        activeSession?.let {
            domain.endRingingSession(it.entityId, it.id)
            getSystemService(NotificationManager::class.java).cancel(notificationId(it.entityId))
        }
        activeSession = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun releaseOutputs() {
        handler.removeCallbacksAndMessages(null)
        runCatching { ringtone?.stop() }
        ringtone = null
        runCatching { vibrator?.cancel() }
        vibrator = null
        wakeLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
    }

    companion object {
        const val ACTION_START = "org.osnative.alarm.action.START_RINGING"
        const val ACTION_DISMISS = "org.osnative.alarm.action.DISMISS"
        const val ACTION_SNOOZE = "org.osnative.alarm.action.SNOOZE"
        const val EXTRA_ENTITY_ID = "alarm_entity_id"
        const val EXTRA_SESSION_ID = "alarm_ringing_session_id"
        private const val CHANNEL_ID = "os_alarm_ringing_v1"
        private val TIME = DateTimeFormatter.ofPattern("HH:mm")

        fun intent(context: Context, action: String, entityId: String, sessionId: String): Intent =
            Intent(context, AlarmRingingService::class.java)
                .setAction(action)
                .putExtra(EXTRA_ENTITY_ID, entityId)
                .putExtra(EXTRA_SESSION_ID, sessionId)
                .setData(sessionUri(entityId, sessionId, action))

        private fun sessionUri(entityId: String, sessionId: String, action: String) =
            Uri.Builder().scheme("osalarm").authority("ringing").appendPath(entityId)
                .appendPath(sessionId).appendPath(action).build()

        private fun notificationId(entityId: String): Int = ("os_alarm_$entityId").hashCode()
    }
}
