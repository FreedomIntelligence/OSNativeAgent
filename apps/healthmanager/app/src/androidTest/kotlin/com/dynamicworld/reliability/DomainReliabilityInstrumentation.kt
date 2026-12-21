package com.dynamicworld.reliability

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import androidx.room.Room
import androidx.room.withTransaction
import com.dynamicworld.healthmanager.NotificationPublication
import com.dynamicworld.healthmanager.database.*
import com.dynamicworld.healthmanager.domain.HealthNotificationOutbox
import com.dynamicworld.healthmanager.domain.WearableSyncService
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Isolated real SQLite/file lifetime; never resets the installed health database. */
class DomainReliabilityInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }
    override fun onStart() {
        val result = Bundle(); val name = "health-reliability-${UUID.randomUUID()}.db"
        var database: HealthDatabase? = null; var checks = 0
        fun expect(value: Boolean) { check(value); checks++ }
        try { runBlocking {
            fun open() = Room.databaseBuilder(targetContext, HealthDatabase::class.java, name)
                .addMigrations(HealthDatabase.MIGRATION_3_4).build()
            database = open(); var db = requireNotNull(database)
            val now = 1_800_000_000_000L
            val rows = JSONArray((0 until 5).map { index -> JSONObject()
                .put("source_id", "sample-$index").put("type", "heart_rate")
                .put("value", JSONObject().put("value", 61 + index)).put("unit", "bpm")
                .put("measured_at", now - (index + 1) * 1_000) })
            WearableSyncService.replacePending(db, rows)
            db.syncStateDao().insert(SyncState(pending_readings_count = 5))
            db.appRuntimeStateDao().insert(AppRuntimeState("consent_wearable", "true"))
            var online = false
            fun service() = WearableSyncService(targetContext, db, { online }, {}, { _, _ -> })
            expect(service().synchronize(now, "probe").last_sync_error == "network_unavailable")
            expect(db.pendingWearableReadingDao().pending().size == 5 && db.vitalReadingDao().getAll().isEmpty())
            online = true
            db.appRuntimeStateDao().insert(AppRuntimeState("consent_wearable", "false"))
            expect(service().synchronize(now, "probe").last_sync_error == "consent_required")
            db.appRuntimeStateDao().insert(AppRuntimeState("consent_wearable", "true"))
            db.openHelper.writableDatabase.execSQL("""CREATE TRIGGER fail_measurement BEFORE INSERT ON vital_readings
                WHEN NEW.handle LIKE '%sample-2' BEGIN SELECT RAISE(ABORT, 'injected import failure'); END""")
            expect(runCatching { service().synchronize(now, "probe") }.isFailure)
            expect(db.vitalReadingDao().getAll().isEmpty() && db.pendingWearableReadingDao().pending().size == 5)
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_measurement")
            expect(service().synchronize(now, "probe").pending_readings_count == 0)
            val imported = db.vitalReadingDao().getAll()
            expect(imported.size == 5 && imported.map { it.timestamp }.toSet() == (0 until 5).map { now - (it + 1) * 1_000 }.toSet())
            expect(imported.map { JSONObject(it.value_json).getInt("value") }.toSet() == (61..65).toSet())
            HealthNotificationOutbox.drain(targetContext, db) { NotificationPublication.RETRYABLE_FAILURE }
            expect(db.appRuntimeStateDao().getAll().any { it.key.startsWith("notification_outbox:") && JSONObject(it.value).getString("state") == "pending" })
            db.close(); database = open(); db = requireNotNull(database)
            var publications = 0
            HealthNotificationOutbox.drain(targetContext, db) { publications++; NotificationPublication.PUBLISHED }
            HealthNotificationOutbox.drain(targetContext, db) { publications++; NotificationPublication.PUBLISHED }
            expect(publications == 1)
            service().synchronize(now + 1_000, "probe")
            expect(db.vitalReadingDao().getAll().size == 5 && db.pendingWearableReadingDao().getAll().all { it.status == "imported" })
            expect(runCatching { db.resetDomain { error("injected seed failure") } }.isFailure)
            expect(db.vitalReadingDao().getAll().size == 5 && db.pendingWearableReadingDao().getAll().size == 5)
            db.resetDomain { db.syncStateDao().insert(SyncState(pending_readings_count = 1)); db.appRuntimeStateDao().insert(AppRuntimeState("consent_wearable", "true")) }
            val missing = service().synchronize(now + 2_000, "probe")
            expect(missing.last_sync_error == "pending_data_unavailable" && missing.pending_readings_count == 1)
            expect(db.vitalReadingDao().getAll().isEmpty())
            val duplicate = JSONArray().put(rows.getJSONObject(0)).put(rows.getJSONObject(0))
            expect(runCatching { WearableSyncService.replacePending(db, duplicate) }.isFailure)
            expect(db.pendingWearableReadingDao().getAll().isEmpty())
            db.vitalReadingDao().insert(VitalReading(handle = "migration-probe", type = "heart_rate",
                value_json = "{\"value\":73}", timestamp = now))
            db.close()
            android.database.sqlite.SQLiteDatabase.openDatabase(targetContext.getDatabasePath(name).absolutePath,
                null, android.database.sqlite.SQLiteDatabase.OPEN_READWRITE).use { old ->
                old.execSQL("DROP TABLE pending_wearable_readings")
                old.version = 3
            }
            database = open(); db = requireNotNull(database)
            expect(db.vitalReadingDao().getByHandle("migration-probe") != null)
            expect(db.pendingWearableReadingDao().getAll().isEmpty())
        }; result.putString("domain_reliability", "passed"); result.putInt("checks", checks)
        } catch (error: Throwable) {
            result.putString("domain_reliability", "failed"); result.putString("error", error.stackTraceToString())
        } finally { database?.close(); targetContext.deleteDatabase(name) }
        finish(if (result.getString("domain_reliability") == "passed") Activity.RESULT_OK else Activity.RESULT_CANCELED, result)
    }
}
