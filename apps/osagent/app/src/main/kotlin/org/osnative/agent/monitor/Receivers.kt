package org.osnative.agent.monitor

import android.app.job.JobInfo
import android.app.ForegroundServiceStartNotAllowedException
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PersistableBundle
import android.util.Log
import org.json.JSONObject
import org.osnative.agent.AgentApplication
import org.osnative.agent.runtime.RuntimeClientService

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        // Re-arm persisted RTC alarms even while offline. Runtime connection
        // recovery can require a network; local deadlines must not wait for it.
        (context.applicationContext as AgentApplication).graph.monitors.reconcileDeadlines()
        val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
        scheduler.schedule(
            JobInfo.Builder(37001, ComponentName(context, AgentJobService::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setMinimumLatency(1_000)
                .setOverrideDeadline(30_000)
                .setExtras(PersistableBundle().apply { putString("reason", intent?.action ?: "boot") })
                .build(),
        )
    }
}

class AgentJobService : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        if (RuntimeClientService.instance != null) return false
        try {
            RuntimeClientService.start(this)
        } catch (error: ForegroundServiceStartNotAllowedException) {
            // A JobScheduler callback is not a foreground-launch exemption.
            // Leave the runtime stopped until the normal Agent UI launch;
            // retrying this same background start cannot grant that exemption.
            Log.w("OsNativeRuntime", "Background runtime start deferred until foreground launch", error)
        }
        // This callback has no asynchronous work; returning false completes it.
        return false
    }
    override fun onStopJob(params: JobParameters?): Boolean = false
}

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val monitorId = intent?.getStringExtra("monitor_id") ?: return
        val app = context.applicationContext as AgentApplication
        app.graph.monitors.onEvent(
            "time",
            "deadline_reached",
            context.packageName,
            JSONObject().put("monitor_id", monitorId),
            "A registered deadline was reached.",
        )
    }
}

class AppEventReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION) return
        val eventType = intent.getStringExtra("event_type") ?: "state_changed"
        val senderPackage = (if (Build.VERSION.SDK_INT >= 34) sentFromPackage else null)
            ?: intent.getStringExtra("provider_package")
            ?: intent.`package`
        val payload = JSONObject()
        for (key in intent.extras?.keySet().orEmpty().sorted().take(24)) {
            if (key in setOf("event_type", "provider_package") || !SAFE_FIELD.matches(key) || FORBIDDEN.any(key::contains)) continue
            when (val value = intent.extras?.get(key)) {
                is String -> payload.put(key, value.take(500))
                is Number, is Boolean -> payload.put(key, value)
            }
        }
        val app = context.applicationContext as AgentApplication
        app.graph.monitors.onEvent("app_event", eventType, senderPackage, payload, "An installed app reported $eventType.")
    }

    companion object {
        const val ACTION = "org.osnative.agent.action.APP_EVENT"
        private val SAFE_FIELD = Regex("[a-z][a-z0-9_]{0,63}")
        private val FORBIDDEN = listOf("password", "passwd", "secret", "token", "cookie", "authorization", "card", "otp")
    }
}
