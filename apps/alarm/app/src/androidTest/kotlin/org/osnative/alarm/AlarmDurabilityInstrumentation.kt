package org.osnative.alarm

import android.Manifest
import android.app.Activity
import android.app.Instrumentation
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import org.json.JSONArray
import org.json.JSONObject
import org.osnative.alarm.data.AlarmOperation
import org.osnative.alarm.data.AlarmRecord
import org.osnative.alarm.data.AlarmStore
import org.osnative.alarm.domain.AlarmDomainService
import org.osnative.alarm.domain.AlarmRingingSessions
import org.osnative.alarm.scheduling.AlarmScheduler
import org.osnative.alarm.ringing.AlarmRingingService
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Real SQLite rollback/reopen and injected Android projection failures; product DB is never reset. */
class AlarmDurabilityInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }

    override fun onStart() {
        val checks = JSONArray()
        val report = JSONObject().put("model_calls", 0).put("checks", checks)
        try {
            check(targetContext.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
                "grant OS Alarm POST_NOTIFICATIONS before this test"
            }
            withStore { store, _ ->
                runCatching {
                    store.transaction {
                        val record = store.insert(sample())
                        store.queueSchedule(record)
                        store.putOperation(operation("rollback", record))
                        error("injected failure before transaction commit")
                    }
                }
                check(store.list().isEmpty() && store.pendingSchedules().isEmpty() && store.operation("rollback") == null)
                checks.put("entity_receipt_projection_intent_roll_back_together")
            }
            withStore { store, name ->
                val record = store.transaction {
                    store.insert(sample().copy(nextTriggerIsSnooze = true, alarmSnoozeUsed = 1)).also {
                        store.queueSchedule(it); store.putOperation(operation("durable", it))
                    }
                }
                val receipt = store.operation("durable")!!.resultJson
                store.close()
                AlarmStore(targetContext, name).use { reopened ->
                    val scheduler = FakeScheduler(targetContext).apply { failProject = true }
                    val domain = AlarmDomainService(targetContext, reopened, scheduler)
                    check(domain.recoverPendingSchedules().getInt("pending") == 1)
                    check(reopened.get(record.entityId)!!.schedulingStatus == "failed")
                    check(reopened.pendingSchedules().single().attempts == 1)
                    scheduler.failProject = false
                    check(domain.recoverPendingSchedules().getInt("pending") == 0)
                    check(reopened.get(record.entityId)!!.schedulingStatus == "scheduled")
                    check(scheduler.applied.single().second == record.nextTriggerAt)
                    check(scheduler.applied.single().third)
                    check(reopened.operation("durable")!!.resultJson == receipt)
                    domain.recoverPendingSchedules()
                    check(scheduler.applied.size == 1)
                }
                checks.put("reopen_retry_preserves_receipt_and_exact_snooze_deadline")
            }
            withStore { store, _ ->
                val scheduler = FakeScheduler(targetContext).apply { failProject = true }
                val domain = AlarmDomainService(targetContext, store, scheduler)
                val time = DateTimeFormatter.ofPattern("uuuuMMdd HHmmss").format(
                    Instant.ofEpochMilli(System.currentTimeMillis() + 3_600_000L).atZone(ZoneId.systemDefault()))
                val args = JSONObject().put("alarmTime", time).put("alarmTitle", "durability-fixture")
                val original = domain.create(args, "create_once", "instrumentation")
                check(store.list().size == 1 && store.pendingSchedules().size == 1)
                check(store.list().single().schedulingStatus == "failed")
                check(domain.create(args, "create_once", "instrumentation").toString() == original.toString())
                check(store.list().size == 1)
                scheduler.failProject = false
                check(domain.create(args, "create_once", "instrumentation").toString() == original.toString())
                check(store.list().single().schedulingStatus == "scheduled" && store.pendingSchedules().isEmpty())
                check(scheduler.applied.size == 1)
                val id = original.getString("entityId")
                val oldVersion = store.get(id)!!.resourceVersion
                domain.modify(JSONObject().put("entityId", id).put("alarmTitle", "updated"), "modify_once", "instrumentation")
                check(domain.onTriggered(id, false, expectedVersion = oldVersion) == null)
                val current = store.get(id)!!
                check(domain.onTriggered(id, false, expectedVersion = current.resourceVersion,
                    expectedTrigger = current.nextTriggerAt) != null)
                check(domain.onTriggered(id, false, expectedVersion = current.resourceVersion,
                    expectedTrigger = current.nextTriggerAt) == null)
                scheduler.failCancel = true
                val deleted = domain.delete(listOf(id), "delete_once", "instrumentation")
                check(deleted.getInt("deleted") == 1 && store.get(id) == null)
                check(store.pendingSchedules().single().cancel)
                scheduler.failCancel = false
                check(domain.delete(listOf(id), "delete_once", "instrumentation").toString() == deleted.toString())
                check(store.pendingSchedules().isEmpty())
                check(domain.onTriggered(id, false, expectedVersion = current.resourceVersion) == null)
                checks.put("domain_replay_does_not_duplicate_and_stale_alarm_callbacks_cannot_ring")
                checks.put("failed_android_cancel_remains_durable_after_entity_deletion")
            }
            verifyRecoveryLock()
            checks.put("precommit_worker_cannot_observe_empty_outbox_before_commit")
            verifyMigration()
            checks.put("v1_migration_preserves_business_record_and_receipt")
            verifyRingingControls()
            checks.put("expired_stopped_or_superseded_ringing_cannot_mutate_entity_or_schedule")
            checks.put("wall_clock_rollback_cannot_extend_ringing_and_live_snooze_still_schedules")
            val oldAction = PendingIntent.getService(targetContext, 3719,
                AlarmRingingService.intent(targetContext, AlarmRingingService.ACTION_SNOOZE, "probe", "session-old"),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val newAction = PendingIntent.getService(targetContext, 3719,
                AlarmRingingService.intent(targetContext, AlarmRingingService.ACTION_SNOOZE, "probe", "session-new"),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            try { check(oldAction != newAction) } finally { oldAction.cancel(); newAction.cancel() }
            checks.put("new_session_cannot_retarget_old_notification_pending_intent")
            report.put("ok", true)
            finish(Activity.RESULT_OK, Bundle().apply { putString("alarm_durability_report", report.toString()) })
        } catch (failure: Throwable) {
            report.put("ok", false).put("error", "${failure.javaClass.simpleName}:${failure.message}")
            finish(Activity.RESULT_CANCELED, Bundle().apply { putString("alarm_durability_report", report.toString()) })
        }
    }

    private fun withStore(block: (AlarmStore, String) -> Unit) {
        val name = "alarm-durability-${UUID.randomUUID()}.db"
        try { AlarmStore(targetContext, name).use { block(it, name) } }
        finally { targetContext.deleteDatabase(name) }
    }

    private fun verifyRingingControls() = withStore { store, _ ->
        val scheduler = FakeScheduler(targetContext)
        val sessions = AlarmRingingSessions()
        val domain = AlarmDomainService(targetContext, store, scheduler, sessions)
        val wall = System.currentTimeMillis()
        val record = store.insert(sample().copy(alarmTime = wall, nextTriggerAt = wall,
            alarmRingDuration = 0.1, alarmSnoozeTotal = 3.0))
        fun trigger(at: Long, elapsed: Long): String {
            val current = checkNotNull(store.get(record.entityId))
            checkNotNull(domain.onTriggered(current.entityId, current.nextTriggerIsSnooze, at,
                current.resourceVersion, current.nextTriggerAt, elapsed))
            return checkNotNull(domain.ringingSession(current.entityId, now = at, elapsedNow = elapsed)).id
        }
        fun rejectWithoutEffects(token: String, at: Long, elapsed: Long) {
            val before = store.get(record.entityId)
            val pending = store.pendingSchedules()
            val applied = scheduler.applied.toList()
            check(runCatching { domain.snooze(record.entityId, token, at, elapsed) }.isFailure)
            check(runCatching { domain.dismissRinging(record.entityId, token, at, elapsed) }.isFailure)
            check(store.get(record.entityId) == before && store.pendingSchedules() == pending && scheduler.applied == applied)
        }
        val expired = trigger(wall, 1000)
        rejectWithoutEffects(expired, wall + 6000, 7000)
        fun prepare(at: Long) {
            val current = checkNotNull(store.get(record.entityId))
            check(store.update(current.copy(alarmState = 1, nextTriggerAt = at,
                resourceVersion = current.resourceVersion + 1)))
        }
        prepare(wall + 1000)
        val stopped = trigger(wall + 1000, 2000)
        check(domain.endRingingSession(record.entityId, stopped))
        rejectWithoutEffects(stopped, wall + 1001, 2001)
        prepare(wall + 2000)
        val old = trigger(wall + 2000, 3000)
        prepare(wall + 3000)
        val live = trigger(wall + 3000, 4000)
        rejectWithoutEffects(old, wall + 3001, 4001)
        check(domain.ringingSession(record.entityId, live, wall + 3001, 4001) != null)
        val snoozed = domain.snooze(record.entityId, live, wall + 3001, 4001)
        check(snoozed.alarmSnoozeUsed == 1 && snoozed.nextTriggerIsSnooze && snoozed.alarmState == 1)
        check(scheduler.applied.last().second == snoozed.nextTriggerAt)
        rejectWithoutEffects(live, wall + 3002, 4002)
        prepare(wall + 4000)
        val rollback = trigger(wall + 4000, 5000)
        rejectWithoutEffects(rollback, wall - 10000, 11000)
    }


    private fun verifyRecoveryLock() = withStore { store, _ ->
        val attempted = CountDownLatch(1)
        val read = CountDownLatch(1)
        val outcome = AtomicReference<Throwable?>()
        val worker: Thread
        synchronized(store) {
            worker = Thread {
                attempted.countDown()
                synchronized(store) {
                    runCatching {
                        check(store.list().size == 1)
                        check(store.pendingSchedules().size == 1)
                        check(store.operation("precommit") != null)
                    }.onFailure { outcome.set(it) }
                    read.countDown()
                }
            }
            // This is the job's earliest possible start, before SQLite commits.
            worker.start()
            check(attempted.await(5, TimeUnit.SECONDS))
            check(!read.await(50, TimeUnit.MILLISECONDS)) { "worker read an empty precommit outbox" }
            store.transaction {
                val record = store.insert(sample())
                store.queueSchedule(record); store.putOperation(operation("precommit", record))
            }
        }
        check(read.await(5, TimeUnit.SECONDS))
        worker.join()
        outcome.get()?.let { throw it }
    }

    private fun verifyMigration() {
        val name = "alarm-v1-migration-${UUID.randomUUID()}.db"
        try {
            targetContext.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
                db.execSQL("""CREATE TABLE alarms(entity_id INTEGER PRIMARY KEY AUTOINCREMENT,
                    alarm_time INTEGER NOT NULL, alarm_title TEXT NOT NULL, alarm_state INTEGER NOT NULL,
                    snooze_duration REAL NOT NULL, snooze_total REAL NOT NULL, snooze_used INTEGER NOT NULL,
                    ring_duration REAL NOT NULL, wake_type INTEGER NOT NULL, days_json TEXT NOT NULL,
                    next_trigger INTEGER, resource_version INTEGER NOT NULL, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)""")
                db.execSQL("""CREATE TABLE operations(operation_id TEXT PRIMARY KEY, operation_type TEXT NOT NULL,
                    fingerprint TEXT NOT NULL, result_json TEXT NOT NULL, actor TEXT NOT NULL, committed_at INTEGER NOT NULL)""")
                val future = System.currentTimeMillis() + 3_600_000L
                db.execSQL("INSERT INTO alarms VALUES(7, ?, 'legacy', 1, 10, 3, 0, 20, 0, '[]', ?, 4, 10, 20)", arrayOf(future, future))
                db.execSQL("INSERT INTO operations VALUES('legacy-op','create_alarm','legacy-fingerprint','{}','legacy',10)")
                db.version = 1
            }
            AlarmStore(targetContext, name).use { upgraded ->
                check(upgraded.get("7")!!.alarmTitle == "legacy")
                check(upgraded.get("7")!!.resourceVersion == 4)
                check(upgraded.operation("legacy-op")!!.fingerprint == "legacy-fingerprint")
                check(upgraded.pendingSchedules().single().entityId == "7")
                check(!upgraded.pendingSchedules().single().isSnooze)
                check(upgraded.readableDatabase.version == 2)
            }
        } finally { targetContext.deleteDatabase(name) }
    }

    private fun sample(): AlarmRecord {
        val now = System.currentTimeMillis()
        return AlarmRecord("", now + 3_600_000L, "fixture", 1, 10.0, 3.0, 0, 20.0,
            0, emptyList(), now + 3_600_000L, 1, now, now)
    }

    private fun operation(id: String, record: AlarmRecord) =
        AlarmOperation(id, "create_alarm", "test-$id", record.toJson().toString(), "instrumentation", System.currentTimeMillis())

    private class FakeScheduler(context: Context) : AlarmScheduler(context) {
        var failProject = false
        var failCancel = false
        val applied = mutableListOf<Triple<String, Long, Boolean>>()
        override fun canScheduleExactAlarms() = true
        override fun project(record: AlarmRecord, triggerAt: Long, isSnooze: Boolean) {
            if (failProject) throw IllegalStateException("injected AlarmManager scheduling failure")
            applied += Triple(record.entityId, triggerAt, isSnooze)
        }
        override fun cancel(entityId: String) {
            if (failCancel) throw IllegalStateException("injected AlarmManager cancellation failure")
        }
    }
}
