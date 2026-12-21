package org.osnative.alarm.ui

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Space
import android.widget.TextView
import org.osnative.alarm.R
import org.osnative.alarm.domain.AlarmDomainService
import org.osnative.alarm.ringing.AlarmRingingService
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class RingingActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private val domain by lazy { AlarmDomainService(applicationContext) }
    private val observeSession = object : Runnable {
        override fun run() {
            val entityId = intent.getStringExtra(AlarmRingingService.EXTRA_ENTITY_ID)
            val sessionId = intent.getStringExtra(AlarmRingingService.EXTRA_SESSION_ID)
            if (entityId == null || sessionId == null || domain.ringingSession(entityId, sessionId) == null) finish()
            else handler.postDelayed(this, 250L)
        }
    }

    override fun onStart() { super.onStart(); handler.post(observeSession) }
    override fun onStop() { handler.removeCallbacks(observeSession); super.onStop() }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON,
        )
        render(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        render(intent)
    }

    private fun render(source: Intent) {
        val entityId = source.getStringExtra(AlarmRingingService.EXTRA_ENTITY_ID) ?: run { finish(); return }
        val sessionId = source.getStringExtra(AlarmRingingService.EXTRA_SESSION_ID) ?: run { finish(); return }
        if (domain.ringingSession(entityId, sessionId) == null) { finish(); return }
        val record = domain.get(entityId) ?: run { finish(); return }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(32), dp(64), dp(32), dp(40))
            setBackgroundColor(Color.rgb(245, 247, 251))
        }
        root.addView(TextView(this).apply {
            text = "ALARM"
            textSize = 16f
            letterSpacing = 0.18f
            setTextColor(Color.rgb(49, 93, 168))
            gravity = Gravity.CENTER
        }, matchWrap())
        root.addView(TextView(this).apply {
            text = TIME.format(Instant.ofEpochMilli(record.alarmTime).atZone(ZoneId.systemDefault()))
            textSize = 72f
            setTextColor(Color.rgb(25, 35, 53))
            gravity = Gravity.CENTER
        }, matchWrap())
        root.addView(TextView(this).apply {
            text = record.alarmTitle.ifBlank { "闹钟" }
            textSize = 24f
            setTextColor(Color.rgb(70, 80, 96))
            gravity = Gravity.CENTER
        }, matchWrap())
        root.addView(Space(this), LinearLayout.LayoutParams(1, 0, 1f))
        root.addView(Button(this).apply {
            id = R.id.alarm_snooze
            text = "Snooze ${record.alarmSnoozeDuration.toInt()} min"
            isEnabled = record.alarmSnoozeUsed < record.alarmSnoozeTotal.toInt()
            contentDescription = "Snooze alarm ${record.alarmTitle}"
            setOnClickListener { command(AlarmRingingService.ACTION_SNOOZE, entityId, sessionId) }
        }, matchHeight(64))
        root.addView(Button(this).apply {
            id = R.id.alarm_dismiss
            text = "Dismiss"
            contentDescription = "Dismiss alarm ${record.alarmTitle}"
            setOnClickListener { command(AlarmRingingService.ACTION_DISMISS, entityId, sessionId) }
        }, matchHeight(72).apply { topMargin = dp(16) })
        setContentView(root)
    }

    private fun command(action: String, entityId: String, sessionId: String) {
        if (domain.ringingSession(entityId, sessionId) != null)
            startService(AlarmRingingService.intent(this, action, entityId, sessionId))
        finish()
    }

    private fun matchWrap() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    private fun matchHeight(dp: Int) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, this.dp(dp))
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        private val TIME = DateTimeFormatter.ofPattern("HH:mm")
    }
}
