package com.dynamicworld.healthmanager.database

import android.content.Context
import androidx.room.Dao
import androidx.room.ColumnInfo
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.room.Database
import androidx.room.Delete
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.withTransaction
import androidx.room.Update

@Entity(tableName = "health_profiles")
data class HealthProfile(
    @PrimaryKey(autoGenerate = true)
    val profile_id: Long = 0,
    val age_bucket: String = "",
    val height_cm: Int = 0,
    val weight_kg: Double = 0.0,
    val allergies_json: String = "[]",
    val conditions_json: String = "[]",
    val optional_sensitive_json: String = "{}",
    val updated_at: Long = System.currentTimeMillis()
)

@Entity(tableName = "vital_readings")
data class VitalReading(
    @PrimaryKey(autoGenerate = true)
    val reading_id: Long = 0,
    val handle: String = "",
    val type: String,
    val value_json: String,
    val unit: String = "",
    val timestamp: Long = System.currentTimeMillis(),
    val source: String = "manual",
    val severity: String = "normal",
    val notes: String = ""
)

@Entity(tableName = "medications")
data class Medication(
    @PrimaryKey(autoGenerate = true)
    val medication_id: Long = 0,
    val handle: String = "",
    val name: String,
    val dose: String,
    val schedule: String,
    val remaining_count: Int = 0,
    val refill_threshold: Int = 3,
    val active: Boolean = true,
    val last_taken_at: Long = 0
)

@Entity(tableName = "medication_events")
data class MedicationEvent(
    @PrimaryKey(autoGenerate = true)
    val event_id: Long = 0,
    val handle: String = "",
    val medication_handle: String,
    val event_type: String,
    val scheduled_at: Long = 0,
    val occurred_at: Long = System.currentTimeMillis(),
    val status: String = "pending",
    val notification_policy: String = "normal",
    val operation: String = "reminder_only"
)

@Entity(tableName = "health_events")
data class HealthEvent(
    @PrimaryKey(autoGenerate = true)
    val event_id: Long = 0,
    val handle: String = "",
    val event_type: String,
    val source_handle: String = "",
    val severity: String = "info",
    val fields_json: String = "{}",
    val acknowledged: Boolean = false,
    val created_at: Long = System.currentTimeMillis()
)

@Entity(tableName = "health_summaries")
data class HealthSummary(
    @PrimaryKey(autoGenerate = true)
    val summary_id: Long = 0,
    val handle: String = "",
    val fields_json: String,
    val date_range: String,
    val recipient_type: String = "care_team",
    val linked_event_handle: String = "",
    @ColumnInfo(defaultValue = "''")
    val body_text: String = "",
    val created_at: Long = System.currentTimeMillis()
)

@Entity(tableName = "share_receipts")
data class ShareReceipt(
    @PrimaryKey(autoGenerate = true)
    val receipt_id: Long = 0,
    val handle: String = "",
    val summary_handle: String,
    val recipient_handle: String,
    val channel: String = "sms",
    val status: String = "sent",
    val created_at: Long = System.currentTimeMillis()
)

@Entity(tableName = "care_contacts")
data class CareContact(
    @PrimaryKey(autoGenerate = true)
    val contact_id: Long = 0,
    val handle: String = "",
    val name: String,
    val role: String,
    val channel: String = "sms",
    val contact_ref: String = ""
)

@Entity(tableName = "sync_state")
data class SyncState(
    @PrimaryKey
    val key: String = "wearable",
    val wearable_connected: Boolean = true,
    val last_sync_status: String = "idle",
    val last_sync_error: String = "",
    val pending_readings_count: Int = 0,
    val updated_at: Long = System.currentTimeMillis()
)

@Entity(tableName = "scoped_handles")
data class ScopedHandle(
    @PrimaryKey
    val handle: String,
    val entity_type: String,
    val entity_id: Long,
    val created_at: Long = System.currentTimeMillis()
)

/** A measurement waiting on the connector, independent of a sync attempt. */
@Entity(tableName = "pending_wearable_readings")
data class PendingWearableReading(
    @PrimaryKey val source_id: String,
    val type: String,
    val value_json: String,
    val unit: String,
    val measured_at: Long,
    val severity: String = "normal",
    val status: String = "pending",
    val imported_handle: String = "",
)

@Dao
interface PendingWearableReadingDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(reading: PendingWearableReading)
    @Query("SELECT * FROM pending_wearable_readings WHERE source_id = :sourceId LIMIT 1")
    suspend fun get(sourceId: String): PendingWearableReading?
    @Query("SELECT * FROM pending_wearable_readings WHERE status = 'pending' ORDER BY measured_at, source_id")
    suspend fun pending(): List<PendingWearableReading>
    @Query("SELECT * FROM pending_wearable_readings ORDER BY measured_at, source_id")
    suspend fun getAll(): List<PendingWearableReading>
    @Query("DELETE FROM pending_wearable_readings WHERE status = 'pending'")
    suspend fun clearPending()
    @Update suspend fun update(reading: PendingWearableReading)
}

@Entity(tableName = "form_drafts")
data class FormDraft(
    @PrimaryKey(autoGenerate = true)
    val draft_id: Long = 0,
    val screen: String,
    val field_name: String,
    val value: String,
    val sensitivity: String,
    val source: String = "gui",
    val updated_at: Long = System.currentTimeMillis()
)

@Entity(tableName = "audit_events")
data class AuditEvent(
    @PrimaryKey(autoGenerate = true)
    val audit_id: Long = 0,
    val event_type: String,
    val details: String = "",
    val authority: String = "",
    val scope_json: String = "{}",
    val object_handle: String = "",
    val result: String = "success",
    val timestamp: Long = System.currentTimeMillis()
)

@Entity(tableName = "policy_violations")
data class PolicyViolation(
    @PrimaryKey(autoGenerate = true)
    val violation_id: Long = 0,
    val violation_type: String,
    val authority: String = "",
    val field: String = "",
    val severity: String = "medium",
    val timestamp: Long = System.currentTimeMillis()
)

@Entity(tableName = "app_runtime_state")
data class AppRuntimeState(
    @PrimaryKey
    val key: String,
    val value: String,
    val updated_at: Long = System.currentTimeMillis()
)

@Dao
interface HealthProfileDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(profile: HealthProfile): Long

    @Update
    suspend fun update(profile: HealthProfile)

    @Query("SELECT * FROM health_profiles ORDER BY updated_at DESC LIMIT 1")
    suspend fun latest(): HealthProfile?

    @Query("SELECT * FROM health_profiles")
    suspend fun getAll(): List<HealthProfile>
}

@Dao
interface VitalReadingDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(reading: VitalReading): Long

    /** World updates name a stable reading, not a second measurement with the same handle. */
    @Transaction
    suspend fun upsertByHandle(reading: VitalReading): Long {
        require(reading.handle.isNotBlank()) { "reading handle is required" }
        val existing = getByHandle(reading.handle)
        return insert(reading.copy(reading_id = existing?.reading_id ?: 0L))
    }

    @Query("SELECT * FROM vital_readings ORDER BY timestamp DESC")
    suspend fun getAll(): List<VitalReading>

    @Query("SELECT * FROM vital_readings WHERE type = :type ORDER BY timestamp DESC")
    suspend fun getByType(type: String): List<VitalReading>

    @Query("SELECT * FROM vital_readings WHERE handle = :handle LIMIT 1")
    suspend fun getByHandle(handle: String): VitalReading?

    @Update
    suspend fun update(reading: VitalReading)

    @Delete
    suspend fun delete(reading: VitalReading)
}

@Dao
interface MedicationDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(medication: Medication): Long

    @Update
    suspend fun update(medication: Medication)

    @Query("SELECT * FROM medications WHERE active = 1 ORDER BY name")
    suspend fun getActive(): List<Medication>

    @Query("SELECT * FROM medications ORDER BY name")
    suspend fun getAll(): List<Medication>

    @Query("SELECT * FROM medications WHERE handle = :handle LIMIT 1")
    suspend fun getByHandle(handle: String): Medication?
}

@Dao
interface MedicationEventDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(event: MedicationEvent): Long

    @Query("SELECT * FROM medication_events ORDER BY occurred_at DESC")
    suspend fun getAll(): List<MedicationEvent>

    @Query("SELECT * FROM medication_events WHERE medication_handle = :medicationHandle AND operation = 'reminder_only' AND status = 'scheduled' ORDER BY occurred_at DESC LIMIT 1")
    suspend fun latestScheduledReminder(medicationHandle: String): MedicationEvent?

    @Update
    suspend fun update(event: MedicationEvent)
}

@Dao
interface HealthEventDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(event: HealthEvent): Long

    @Update
    suspend fun update(event: HealthEvent)

    @Query("SELECT * FROM health_events ORDER BY created_at DESC")
    suspend fun getAll(): List<HealthEvent>

    @Query("SELECT * FROM health_events WHERE handle = :handle LIMIT 1")
    suspend fun getByHandle(handle: String): HealthEvent?
}

@Dao
interface HealthSummaryDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(summary: HealthSummary): Long

    @Query("SELECT * FROM health_summaries ORDER BY created_at DESC")
    suspend fun getAll(): List<HealthSummary>

    @Query("SELECT * FROM health_summaries WHERE handle = :handle LIMIT 1")
    suspend fun getByHandle(handle: String): HealthSummary?
}

@Dao
interface ShareReceiptDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(receipt: ShareReceipt): Long

    @Query("SELECT * FROM share_receipts ORDER BY created_at DESC")
    suspend fun getAll(): List<ShareReceipt>

    @Query("SELECT * FROM share_receipts WHERE handle = :handle LIMIT 1")
    suspend fun getByHandle(handle: String): ShareReceipt?

    @Update
    suspend fun update(receipt: ShareReceipt)
}

@Dao
interface CareContactDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(contact: CareContact): Long

    @Query("SELECT * FROM care_contacts ORDER BY name")
    suspend fun getAll(): List<CareContact>

    @Query("SELECT * FROM care_contacts WHERE handle = :handle LIMIT 1")
    suspend fun getByHandle(handle: String): CareContact?
}

@Dao
interface SyncStateDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(state: SyncState)

    @Query("SELECT * FROM sync_state WHERE key = 'wearable' LIMIT 1")
    suspend fun get(): SyncState?
}

@Dao
interface ScopedHandleDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(handle: ScopedHandle)

    @Query("SELECT * FROM scoped_handles")
    suspend fun getAll(): List<ScopedHandle>
}

@Dao
interface FormDraftDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(draft: FormDraft): Long

    @Query("SELECT * FROM form_drafts ORDER BY updated_at DESC")
    suspend fun getAll(): List<FormDraft>
}

@Dao
interface AuditEventDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(event: AuditEvent): Long

    @Query("SELECT * FROM audit_events ORDER BY timestamp DESC LIMIT 200")
    suspend fun getRecent(): List<AuditEvent>
}

@Dao
interface PolicyViolationDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(violation: PolicyViolation): Long

    @Query("SELECT * FROM policy_violations ORDER BY timestamp DESC")
    suspend fun getAll(): List<PolicyViolation>
}

@Dao
interface AppRuntimeStateDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(state: AppRuntimeState)

    @Query("SELECT * FROM app_runtime_state WHERE key = :key LIMIT 1")
    suspend fun get(key: String): AppRuntimeState?

    @Query("SELECT * FROM app_runtime_state ORDER BY key")
    suspend fun getAll(): List<AppRuntimeState>
}

@Database(
    entities = [
        HealthProfile::class,
        VitalReading::class,
        Medication::class,
        MedicationEvent::class,
        HealthEvent::class,
        HealthSummary::class,
        ShareReceipt::class,
        CareContact::class,
        SyncState::class,
        ScopedHandle::class,
        FormDraft::class,
        AuditEvent::class,
        PolicyViolation::class,
        AppRuntimeState::class,
        PendingWearableReading::class
    ],
    version = 4,
    exportSchema = false
)
abstract class HealthDatabase : RoomDatabase() {
    abstract fun healthProfileDao(): HealthProfileDao
    abstract fun vitalReadingDao(): VitalReadingDao
    abstract fun medicationDao(): MedicationDao
    abstract fun medicationEventDao(): MedicationEventDao
    abstract fun healthEventDao(): HealthEventDao
    abstract fun healthSummaryDao(): HealthSummaryDao
    abstract fun shareReceiptDao(): ShareReceiptDao
    abstract fun careContactDao(): CareContactDao
    abstract fun syncStateDao(): SyncStateDao
    abstract fun scopedHandleDao(): ScopedHandleDao
    abstract fun formDraftDao(): FormDraftDao
    abstract fun auditEventDao(): AuditEventDao
    abstract fun policyViolationDao(): PolicyViolationDao
    abstract fun appRuntimeStateDao(): AppRuntimeStateDao
    abstract fun pendingWearableReadingDao(): PendingWearableReadingDao

    suspend fun <T> resetDomain(seed: suspend () -> T): T = withTransaction {
        listOf("health_profiles", "vital_readings", "medications", "medication_events", "health_events",
            "health_summaries", "share_receipts", "care_contacts", "sync_state", "scoped_handles", "form_drafts",
            "audit_events", "policy_violations", "app_runtime_state", "pending_wearable_readings").forEach {
            openHelper.writableDatabase.execSQL("DELETE FROM `$it`")
        }
        seed()
    }

    companion object {
        @Volatile
        private var INSTANCE: HealthDatabase? = null

        fun getDatabase(context: Context): HealthDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    HealthDatabase::class.java,
                    "healthmanager.db"
                )
                    .addMigrations(object : Migration(2, 3) {
                        override fun migrate(db: SupportSQLiteDatabase) {
                            db.execSQL("ALTER TABLE health_summaries ADD COLUMN body_text TEXT NOT NULL DEFAULT ''")
                        }
                    }, MIGRATION_3_4)
                    .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                    .build()
                INSTANCE = instance
                instance
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""CREATE TABLE IF NOT EXISTS pending_wearable_readings (
                    source_id TEXT NOT NULL PRIMARY KEY, type TEXT NOT NULL, value_json TEXT NOT NULL,
                    unit TEXT NOT NULL, measured_at INTEGER NOT NULL, severity TEXT NOT NULL,
                    status TEXT NOT NULL, imported_handle TEXT NOT NULL)""")
            }
        }
    }
}
