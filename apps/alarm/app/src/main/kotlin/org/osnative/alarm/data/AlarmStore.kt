package org.osnative.alarm.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray

/** The only durable Alarm product state. AlarmManager contains projections only. */
class AlarmStore internal constructor(context: Context, databaseName: String = "os-alarm.db") : SQLiteOpenHelper(
    context,
    databaseName,
    null,
    2,
) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE alarms(
              entity_id INTEGER PRIMARY KEY AUTOINCREMENT,
              alarm_time INTEGER NOT NULL,
              alarm_title TEXT NOT NULL,
              alarm_state INTEGER NOT NULL,
              snooze_duration REAL NOT NULL,
              snooze_total REAL NOT NULL,
              snooze_used INTEGER NOT NULL,
              ring_duration REAL NOT NULL,
              wake_type INTEGER NOT NULL,
              days_json TEXT NOT NULL,
              next_trigger INTEGER,
              next_trigger_is_snooze INTEGER NOT NULL DEFAULT 0,
              delivery_outcome TEXT NOT NULL DEFAULT '',
              delivery_reason TEXT NOT NULL DEFAULT '',
              resource_version INTEGER NOT NULL,
              created_at INTEGER NOT NULL,
              updated_at INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX alarms_next_trigger ON alarms(alarm_state, next_trigger)")
        db.execSQL(
            """
            CREATE TABLE operations(
              operation_id TEXT PRIMARY KEY,
              operation_type TEXT NOT NULL,
              fingerprint TEXT NOT NULL,
              result_json TEXT NOT NULL,
              actor TEXT NOT NULL,
              committed_at INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        createScheduleRequests(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE alarms ADD COLUMN next_trigger_is_snooze INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE alarms ADD COLUMN delivery_outcome TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE alarms ADD COLUMN delivery_reason TEXT NOT NULL DEFAULT ''")
            createScheduleRequests(db)
            // Preserve v1 records and receipts. Restore their existing trigger;
            // pre-v2 snooze identity was not persisted and cannot be fabricated.
            db.execSQL("""
                INSERT INTO schedule_requests(entity_id, resource_version, cancel, trigger_at, is_snooze, attempts, last_error)
                SELECT entity_id, resource_version, 0, COALESCE(next_trigger, alarm_time), 0, 0, ''
                FROM alarms WHERE alarm_state=1
            """.trimIndent())
        }
    }

    /** Entity, receipt and projection intent either all commit or all roll back. */
    @Synchronized
    fun <T> transaction(block: () -> T): T {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val result = block()
            db.setTransactionSuccessful()
            return result
        } finally {
            db.endTransaction()
        }
    }

    private fun createScheduleRequests(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE schedule_requests(
              entity_id TEXT PRIMARY KEY,
              resource_version INTEGER NOT NULL,
              cancel INTEGER NOT NULL,
              trigger_at INTEGER,
              is_snooze INTEGER NOT NULL,
              attempts INTEGER NOT NULL DEFAULT 0,
              last_error TEXT NOT NULL DEFAULT ''
            )
        """.trimIndent())
    }

    @Synchronized
    fun queueSchedule(record: AlarmRecord) {
        queueScheduleRequest(record.entityId, record.resourceVersion, record.alarmState != 1,
            record.nextTriggerAt, record.nextTriggerIsSnooze)
    }

    @Synchronized
    fun queueCancel(entityId: String, resourceVersion: Int = 0) {
        queueScheduleRequest(entityId, resourceVersion, true, null, false)
    }

    private fun queueScheduleRequest(entityId: String, version: Int, cancel: Boolean, trigger: Long?, snooze: Boolean) {
        require(cancel || trigger != null) { "enabled alarm requires a desired trigger" }
        writableDatabase.insertWithOnConflict("schedule_requests", null, ContentValues().apply {
            put("entity_id", entityId); put("resource_version", version)
            put("cancel", if (cancel) 1 else 0)
            if (trigger == null) putNull("trigger_at") else put("trigger_at", trigger)
            put("is_snooze", if (snooze) 1 else 0); put("attempts", 0); put("last_error", "")
        }, SQLiteDatabase.CONFLICT_REPLACE).also { check(it != -1L) { "cannot persist alarm schedule request" } }
    }

    @Synchronized
    fun pendingSchedules(): List<AlarmScheduleRequest> = readableDatabase.query(
        "schedule_requests", SCHEDULE_PROJECTION, null, null, null, null, "entity_id ASC",
    ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.scheduleRequest()) } }

    @Synchronized
    fun acknowledgeSchedule(request: AlarmScheduleRequest) {
        writableDatabase.delete("schedule_requests", "entity_id=? AND resource_version=?",
            arrayOf(request.entityId, request.resourceVersion.toString()))
    }

    @Synchronized
    fun failSchedule(request: AlarmScheduleRequest, error: String) {
        writableDatabase.execSQL(
            "UPDATE schedule_requests SET attempts=attempts+1, last_error=? WHERE entity_id=? AND resource_version=?",
            arrayOf(error.take(500), request.entityId, request.resourceVersion),
        )
    }

    private fun scheduleRequest(entityId: String): AlarmScheduleRequest? = readableDatabase.query(
        "schedule_requests", SCHEDULE_PROJECTION, "entity_id=?", arrayOf(entityId), null, null, null, "1",
    ).use { cursor -> if (cursor.moveToFirst()) cursor.scheduleRequest() else null }

    private fun Cursor.scheduleRequest() = AlarmScheduleRequest(
        getString(0), getInt(1), getInt(2) != 0, if (isNull(3)) null else getLong(3),
        getInt(4) != 0, getInt(5), getString(6),
    )

    @Synchronized
    fun insert(template: AlarmRecord): AlarmRecord {
        val id = writableDatabase.insertOrThrow("alarms", null, values(template, includeId = false))
        return template.copy(entityId = id.toString())
    }

    @Synchronized
    fun update(record: AlarmRecord): Boolean = writableDatabase.update(
        "alarms",
        values(record, includeId = false),
        "entity_id=?",
        arrayOf(record.entityId),
    ) == 1

    @Synchronized
    fun get(entityId: String): AlarmRecord? = readableDatabase.query(
        "alarms",
        PROJECTION,
        "entity_id=?",
        arrayOf(entityId),
        null,
        null,
        null,
        "1",
    ).use { cursor -> if (cursor.moveToFirst()) cursor.record() else null }

    @Synchronized
    fun list(): List<AlarmRecord> = readableDatabase.query(
        "alarms",
        PROJECTION,
        null,
        null,
        null,
        null,
        "created_at ASC, entity_id ASC",
    ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.record()) } }

    @Synchronized
    fun delete(entityIds: Collection<String>): Int {
        var deleted = 0
        writableDatabase.beginTransaction()
        try {
            entityIds.distinct().forEach { entityId ->
                deleted += writableDatabase.delete("alarms", "entity_id=?", arrayOf(entityId))
            }
            writableDatabase.setTransactionSuccessful()
        } finally {
            writableDatabase.endTransaction()
        }
        return deleted
    }

    fun operation(operationId: String): AlarmOperation? = readableDatabase.query(
        "operations",
        arrayOf("operation_id", "operation_type", "fingerprint", "result_json", "actor", "committed_at"),
        "operation_id=?",
        arrayOf(operationId),
        null,
        null,
        null,
        "1",
    ).use { cursor ->
        if (!cursor.moveToFirst()) null else AlarmOperation(
            cursor.getString(0), cursor.getString(1), cursor.getString(2),
            cursor.getString(3), cursor.getString(4), cursor.getLong(5),
        )
    }

    @Synchronized
    fun putOperation(operation: AlarmOperation) {
        writableDatabase.insertOrThrow("operations", null, ContentValues().apply {
            put("operation_id", operation.operationId)
            put("operation_type", operation.operationType)
            put("fingerprint", operation.fingerprint)
            put("result_json", operation.resultJson)
            put("actor", operation.actor)
            put("committed_at", operation.committedAt)
        })
    }

    @Synchronized
    fun clear() {
        writableDatabase.beginTransaction()
        try {
            writableDatabase.delete("alarms", null, null)
            writableDatabase.delete("operations", null, null)
            writableDatabase.delete("schedule_requests", null, null)
            writableDatabase.setTransactionSuccessful()
        } finally {
            writableDatabase.endTransaction()
        }
    }

    private fun values(record: AlarmRecord, includeId: Boolean): ContentValues = ContentValues().apply {
        if (includeId) put("entity_id", record.entityId)
        put("alarm_time", record.alarmTime)
        put("alarm_title", record.alarmTitle)
        put("alarm_state", record.alarmState)
        put("snooze_duration", record.alarmSnoozeDuration)
        put("snooze_total", record.alarmSnoozeTotal)
        put("snooze_used", record.alarmSnoozeUsed)
        put("ring_duration", record.alarmRingDuration)
        put("wake_type", record.daysOfWakeType)
        put("days_json", JSONArray(record.daysOfWeek).toString())
        if (record.nextTriggerAt == null) putNull("next_trigger") else put("next_trigger", record.nextTriggerAt)
        put("next_trigger_is_snooze", if (record.nextTriggerIsSnooze) 1 else 0)
        put("delivery_outcome", record.deliveryOutcome)
        put("delivery_reason", record.deliveryReason)
        put("resource_version", record.resourceVersion)
        put("created_at", record.createdAt)
        put("updated_at", record.updatedAt)
    }

    private fun Cursor.record(): AlarmRecord {
        val pending = scheduleRequest(getLong(0).toString())
        return AlarmRecord(
            entityId = getLong(0).toString(),
            alarmTime = getLong(1),
            alarmTitle = getString(2),
            alarmState = getInt(3),
            alarmSnoozeDuration = getDouble(4),
            alarmSnoozeTotal = getDouble(5),
            alarmSnoozeUsed = getInt(6),
            alarmRingDuration = getDouble(7),
            daysOfWakeType = getInt(8),
            daysOfWeek = JSONArray(getString(9)).let { array ->
                List(array.length()) { index -> array.getInt(index) }
            },
            nextTriggerAt = if (isNull(10)) null else getLong(10),
            resourceVersion = getInt(11),
            createdAt = getLong(12),
            updatedAt = getLong(13),
            nextTriggerIsSnooze = getInt(14) != 0,
            schedulingStatus = when {
                getString(15) == "missed" -> "missed"
                pending != null && pending.lastError.isNotEmpty() -> "failed"
                pending != null -> "pending"
                getInt(3) == 1 -> "scheduled"
                else -> "inactive"
            },
            schedulingError = pending?.lastError.orEmpty(),
            deliveryOutcome = getString(15), deliveryReason = getString(16),
        )
    }

    companion object {
        private val PROJECTION = arrayOf(
            "entity_id", "alarm_time", "alarm_title", "alarm_state", "snooze_duration",
            "snooze_total", "snooze_used", "ring_duration", "wake_type", "days_json", "next_trigger",
            "resource_version", "created_at", "updated_at", "next_trigger_is_snooze", "delivery_outcome", "delivery_reason",
        )
        private val SCHEDULE_PROJECTION = arrayOf(
            "entity_id", "resource_version", "cancel", "trigger_at", "is_snooze", "attempts", "last_error",
        )

        @Volatile private var instance: AlarmStore? = null

        fun get(context: Context): AlarmStore = instance ?: synchronized(this) {
            instance ?: AlarmStore(context.applicationContext).also { instance = it }
        }
    }
}
