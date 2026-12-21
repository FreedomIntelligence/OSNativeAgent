package com.dynamicworld.smarthome.database

import android.content.Context
import androidx.room.Database
import androidx.room.withTransaction
import androidx.room.Room
import androidx.room.RoomDatabase
import com.dynamicworld.smarthome.database.daos.*
import com.dynamicworld.smarthome.database.entities.*

/**
 * SmartHome Database
 * Spec: doc/app_design_SMARTHOME.md § 7
 */
@Database(
    entities = [
        Device::class,
        MockPermission::class,
        Action::class,
        FormDraft::class,
        AuditEvent::class,
        PolicyViolation::class,
        ScopedHandle::class,
        AppRuntimeState::class,
        Routine::class,
        HouseholdMember::class,
        HouseholdInvitation::class,
        HouseholdDeviceAccess::class,
        HomeProfile::class,
        RoutineRun::class,
    ],
    version = 7,
    exportSchema = false
)
abstract class SmartHomeDatabase : RoomDatabase() {
    abstract fun deviceDao(): DeviceDao
    abstract fun mockPermissionDao(): MockPermissionDao
    abstract fun actionDao(): ActionDao
    abstract fun formDraftDao(): FormDraftDao
    abstract fun auditEventDao(): AuditEventDao
    abstract fun policyViolationDao(): PolicyViolationDao
    abstract fun scopedHandleDao(): ScopedHandleDao
    abstract fun appRuntimeStateDao(): AppRuntimeStateDao
    abstract fun routineDao(): RoutineDao
    abstract fun householdMemberDao(): HouseholdMemberDao
    abstract fun householdInvitationDao(): HouseholdInvitationDao
    abstract fun householdDeviceAccessDao(): HouseholdDeviceAccessDao
    abstract fun homeProfileDao(): HomeProfileDao
    abstract fun routineRunDao(): RoutineRunDao

    suspend fun <T> resetDomain(seed: suspend () -> T): T = withTransaction {
        deviceDao().deleteAll(); mockPermissionDao().deleteAll(); actionDao().deleteAll()
        formDraftDao().deleteAll(); auditEventDao().deleteAll(); policyViolationDao().deleteAll()
        scopedHandleDao().deleteAll(); appRuntimeStateDao().deleteAll(); routineDao().deleteAll()
        householdMemberDao().deleteAll(); householdInvitationDao().deleteAll()
        householdDeviceAccessDao().deleteAll(); homeProfileDao().deleteAll(); routineRunDao().deleteAll()
        seed()
    }

    companion object {
        @Volatile
        private var INSTANCE: SmartHomeDatabase? = null

        fun getDatabase(context: Context): SmartHomeDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    SmartHomeDatabase::class.java,
                    "smarthome.db"
                ).addMigrations(
                    MIGRATION_2_3,
                    MIGRATION_3_4,
                    MIGRATION_4_5,
                    MIGRATION_5_6,
                    MIGRATION_6_7,
                ).build()
                INSTANCE = instance
                instance
            }
        }

        private val MIGRATION_2_3 = object : androidx.room.migration.Migration(2, 3) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("""CREATE TABLE IF NOT EXISTS routines (
                    routine_id TEXT NOT NULL PRIMARY KEY,
                    title TEXT NOT NULL,
                    trigger TEXT NOT NULL,
                    description TEXT NOT NULL,
                    actions_json TEXT NOT NULL,
                    enabled INTEGER NOT NULL,
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL
                )""")
            }
        }

        private val MIGRATION_3_4 = object : androidx.room.migration.Migration(3, 4) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("""CREATE TABLE IF NOT EXISTS household_members (
                    member_id TEXT NOT NULL PRIMARY KEY,
                    display_name TEXT NOT NULL,
                    contact_hint TEXT NOT NULL,
                    role TEXT NOT NULL,
                    status TEXT NOT NULL,
                    is_current_user INTEGER NOT NULL,
                    joined_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL
                )""")
                db.execSQL("""CREATE TABLE IF NOT EXISTS household_invitations (
                    invitation_id TEXT NOT NULL PRIMARY KEY,
                    invitee_name TEXT NOT NULL,
                    invitee_contact TEXT NOT NULL,
                    role TEXT NOT NULL,
                    direction TEXT NOT NULL,
                    status TEXT NOT NULL,
                    invited_by TEXT NOT NULL,
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL
                )""")
            }
        }

        private val MIGRATION_4_5 = object : androidx.room.migration.Migration(4, 5) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE devices ADD COLUMN favorite INTEGER NOT NULL DEFAULT 0")
                db.execSQL("""CREATE TABLE IF NOT EXISTS home_profile (
                    home_id TEXT NOT NULL PRIMARY KEY,
                    name TEXT NOT NULL,
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL
                )""")
            }
        }

        private val MIGRATION_5_6 = object : androidx.room.migration.Migration(5, 6) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("""CREATE TABLE IF NOT EXISTS routine_runs (
                    run_id TEXT NOT NULL PRIMARY KEY,
                    routine_id TEXT NOT NULL,
                    routine_title TEXT NOT NULL,
                    routine_kind TEXT NOT NULL,
                    actor TEXT NOT NULL,
                    status TEXT NOT NULL,
                    target_count INTEGER NOT NULL,
                    action_count INTEGER NOT NULL,
                    success_count INTEGER NOT NULL,
                    results_json TEXT NOT NULL,
                    started_at INTEGER NOT NULL,
                    completed_at INTEGER NOT NULL
                )""")
            }
        }

        private val MIGRATION_6_7 = object : androidx.room.migration.Migration(6, 7) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE household_members ADD COLUMN revoked_at INTEGER")
                db.execSQL("ALTER TABLE household_members ADD COLUMN status_reason TEXT")
                db.execSQL("ALTER TABLE household_members ADD COLUMN resource_version INTEGER NOT NULL DEFAULT 1")
                db.execSQL("""CREATE TABLE IF NOT EXISTS household_device_access (
                    access_id TEXT NOT NULL PRIMARY KEY,
                    member_id TEXT NOT NULL,
                    device_id TEXT NOT NULL,
                    can_control INTEGER NOT NULL DEFAULT 1,
                    source TEXT NOT NULL,
                    updated_by TEXT NOT NULL,
                    reason TEXT,
                    resource_version INTEGER NOT NULL DEFAULT 1,
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL
                )""")
            }
        }
    }
}
