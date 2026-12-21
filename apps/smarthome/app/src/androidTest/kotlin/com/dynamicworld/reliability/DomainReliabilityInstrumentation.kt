package com.dynamicworld.reliability

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import androidx.room.Room
import androidx.room.withTransaction
import com.dynamicworld.smarthome.NotificationPublication
import com.dynamicworld.smarthome.database.SmartHomeDatabase
import com.dynamicworld.smarthome.database.entities.AppRuntimeState
import com.dynamicworld.smarthome.database.entities.Device
import com.dynamicworld.smarthome.domain.SmartHomeNotificationOutbox
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.util.UUID

class DomainReliabilityInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }
    override fun onStart() {
        val result = Bundle(); val name = "home-reliability-${UUID.randomUUID()}.db"
        var database: SmartHomeDatabase? = null; var checks = 0
        fun expect(value: Boolean) { check(value); checks++ }
        try { runBlocking {
            fun open() = Room.databaseBuilder(targetContext, SmartHomeDatabase::class.java, name).build()
            database = open(); var db = requireNotNull(database)
            val initial = Device(device_id = "probe-light", name = "Probe", type = "bulb", room = "Probe",
                status = "online", state = "{\"power\":\"off\"}", created_at = 1, updated_at = 1)
            db.deviceDao().insert(initial)
            expect(runCatching { db.resetDomain { error("injected reset failure") } }.isFailure)
            expect(db.deviceDao().getDeviceById("probe-light")?.state == initial.state)
            expect(runCatching { db.withTransaction {
                val row = requireNotNull(db.deviceDao().getDeviceById("probe-light"))
                db.deviceDao().update(row.copy(state = "{\"power\":\"on\"}"))
                SmartHomeNotificationOutbox.enqueue(db, "probe-failed", "device_state_changed", "probe-light", "Probe on", 2)
                error("injected commit failure")
            } }.isFailure)
            expect(db.deviceDao().getDeviceById("probe-light")?.state == initial.state)
            expect(db.appRuntimeStateDao().get("notification_outbox:probe-failed") == null)
            db.withTransaction {
                val row = requireNotNull(db.deviceDao().getDeviceById("probe-light"))
                db.deviceDao().update(row.copy(state = "{\"power\":\"on\"}", resource_version = 2))
                db.appRuntimeStateDao().insert(AppRuntimeState("world_event:probe-change", "accepted", 2))
                SmartHomeNotificationOutbox.enqueue(db, "probe-change", "device_state_changed", "probe-light", "Probe on", 2)
            }
            SmartHomeNotificationOutbox.drain(targetContext, db) { NotificationPublication.RETRYABLE_FAILURE }
            expect(JSONObject(requireNotNull(db.appRuntimeStateDao().get("notification_outbox:probe-change")).value).getString("state") == "pending")
            db.close(); database = open(); db = requireNotNull(database)
            var publications = 0
            SmartHomeNotificationOutbox.drain(targetContext, db) { publications++; NotificationPublication.PUBLISHED }
            SmartHomeNotificationOutbox.drain(targetContext, db) { publications++; NotificationPublication.PUBLISHED }
            expect(publications == 1 && db.deviceDao().getDeviceById("probe-light")?.resource_version == 2L)
            expect(db.appRuntimeStateDao().get("world_event:probe-change") != null)
            db.withTransaction { SmartHomeNotificationOutbox.enqueue(db, "probe-suppressed", "device_state_changed", "probe-light", "Probe", 3) }
            SmartHomeNotificationOutbox.drain(targetContext, db) { NotificationPublication.SUPPRESSED }
            expect(JSONObject(requireNotNull(db.appRuntimeStateDao().get("notification_outbox:probe-suppressed")).value).getString("state") == "suppressed")
            db.resetDomain { db.appRuntimeStateDao().insert(AppRuntimeState("new-episode", "complete", 4)) }
            expect(db.deviceDao().getAll().isEmpty() && db.appRuntimeStateDao().get("world_event:probe-change") == null)
            expect(db.appRuntimeStateDao().get("new-episode")?.value == "complete")
        }; result.putString("domain_reliability", "passed"); result.putInt("checks", checks)
        } catch (error: Throwable) {
            result.putString("domain_reliability", "failed"); result.putString("error", error.stackTraceToString())
        } finally { database?.close(); targetContext.deleteDatabase(name) }
        finish(if (result.getString("domain_reliability") == "passed") Activity.RESULT_OK else Activity.RESULT_CANCELED, result)
    }
}
