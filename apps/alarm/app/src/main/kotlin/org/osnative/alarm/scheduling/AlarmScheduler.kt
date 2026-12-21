package org.osnative.alarm.scheduling

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import org.osnative.alarm.data.AlarmRecord
import org.osnative.alarm.domain.AlarmCapabilityException
import org.osnative.alarm.domain.AlarmContractError
import org.osnative.alarm.domain.AlarmSchedulePolicy
import org.osnative.alarm.ui.MainActivity

/** Projects canonical Alarm records into Android AlarmManager. */
open class AlarmScheduler(context: Context) {
    private val appContext = context.applicationContext
    private val manager = appContext.getSystemService(AlarmManager::class.java)
        ?: error("AlarmManager is unavailable")

    fun schedule(record: AlarmRecord, now: Long = System.currentTimeMillis()): Long {
        ensureExactAlarmAccess()
        val trigger = AlarmSchedulePolicy.nextTrigger(
            record.alarmTime,
            record.daysOfWakeType,
            record.daysOfWeek.toSet(),
            now,
        ) ?: throw IllegalArgumentException("alarm has no future trigger under its repeat rule")
        set(record.entityId, trigger, isSnooze = false)
        return trigger
    }

    fun scheduleSnooze(entityId: String, triggerAt: Long) {
        ensureExactAlarmAccess()
        require(triggerAt > System.currentTimeMillis()) { "snooze trigger must be in the future" }
        set(entityId, triggerAt, isSnooze = true)
    }

    /** Apply exactly the persisted desired trigger, including a recovered snooze. */
    open fun project(record: AlarmRecord, triggerAt: Long, isSnooze: Boolean) {
        ensureExactAlarmAccess()
        set(record.entityId, triggerAt, isSnooze, record.resourceVersion)
    }

    open fun cancel(entityId: String) {
        manager.cancel(triggerIntent(entityId, false))
    }

    open fun canScheduleExactAlarms(): Boolean = manager.canScheduleExactAlarms()

    private fun set(entityId: String, triggerAt: Long, isSnooze: Boolean, version: Int = 0) {
        val show = PendingIntent.getActivity(
            appContext,
            entityId.hashCode(),
            Intent(appContext, MainActivity::class.java)
                .setAction(Intent.ACTION_VIEW)
                .setData(Uri.parse("osalarm://alarm/${Uri.encode(entityId)}"))
                .putExtra(EXTRA_ENTITY_ID, entityId)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        manager.setAlarmClock(
            AlarmManager.AlarmClockInfo(triggerAt, show),
            triggerIntent(entityId, isSnooze, version, triggerAt),
        )
    }

    private fun triggerIntent(entityId: String, isSnooze: Boolean, version: Int = 0, triggerAt: Long = 0): PendingIntent = PendingIntent.getBroadcast(
        appContext,
        entityId.hashCode(),
        Intent(appContext, AlarmTriggerReceiver::class.java)
            .setAction(ACTION_TRIGGER)
            .setData(Uri.parse("osalarm://trigger/${Uri.encode(entityId)}"))
            .putExtra(EXTRA_ENTITY_ID, entityId)
            .putExtra(EXTRA_IS_SNOOZE, isSnooze)
            .putExtra(EXTRA_RESOURCE_VERSION, version)
            .putExtra(EXTRA_TRIGGER_AT, triggerAt),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun ensureExactAlarmAccess() {
        if (!manager.canScheduleExactAlarms()) {
            throw AlarmCapabilityException(
                AlarmContractError.USER_ACTION_REQUIRED,
                "EXACT_ALARM_ACCESS_REQUIRED",
                "Allow exact alarms for OS Alarm and retry",
            )
        }
    }

    companion object {
        const val ACTION_TRIGGER = "org.osnative.alarm.action.TRIGGER"
        const val EXTRA_ENTITY_ID = "alarm_entity_id"
        const val EXTRA_IS_SNOOZE = "alarm_is_snooze"
        const val EXTRA_RESOURCE_VERSION = "alarm_resource_version"
        const val EXTRA_TRIGGER_AT = "alarm_trigger_at"
    }
}
