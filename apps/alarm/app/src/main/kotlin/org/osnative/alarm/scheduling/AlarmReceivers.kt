package org.osnative.alarm.scheduling

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.osnative.alarm.domain.AlarmDomainService
import org.osnative.alarm.ringing.AlarmRingingService

class AlarmTriggerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != AlarmScheduler.ACTION_TRIGGER) return
        val entityId = intent.getStringExtra(AlarmScheduler.EXTRA_ENTITY_ID) ?: return
        val isSnooze = intent.getBooleanExtra(AlarmScheduler.EXTRA_IS_SNOOZE, false)
        val pending = goAsync()
        Thread {
            try {
                val domain = AlarmDomainService(context.applicationContext)
                val record = domain.onTriggered(
                    entityId, isSnooze,
                    expectedVersion = intent.getIntExtra(AlarmScheduler.EXTRA_RESOURCE_VERSION, 0).takeIf { it > 0 },
                    expectedTrigger = intent.getLongExtra(AlarmScheduler.EXTRA_TRIGGER_AT, 0).takeIf { it > 0 },
                )
                if (record != null) {
                    val session = domain.ringingSession(entityId)
                        ?.takeIf { it.resourceVersion == record.resourceVersion + 1 } ?: return@Thread
                    context.startForegroundService(
                        AlarmRingingService.intent(context, AlarmRingingService.ACTION_START, entityId, session.id),
                    )
                }
            } finally {
                pending.finish()
            }
        }.start()
    }
}

class AlarmBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val pending = goAsync()
        Thread {
            try {
                AlarmDomainService(context.applicationContext).rescheduleAll()
            } finally {
                pending.finish()
            }
        }.start()
    }
}
