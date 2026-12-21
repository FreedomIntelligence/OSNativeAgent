package com.dynamicworld.calendar.database

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.dynamicworld.calendar.database.entities.*
import com.dynamicworld.calendar.database.daos.*

@Database(
    entities = [
        Event::class,
        ScopedHandle::class,
        AuditEvent::class,
        AppRuntimeState::class,
        CalendarOperationRecord::class,
        CalendarOutboxRecord::class,
        CalendarSource::class,
    ],
    version = 11,
    exportSchema = false
)
abstract class CalendarDatabase : RoomDatabase() {
    abstract fun eventDao(): EventDao
    abstract fun scopedHandleDao(): ScopedHandleDao
    abstract fun auditEventDao(): AuditEventDao
    abstract fun appRuntimeStateDao(): AppRuntimeStateDao
    abstract fun calendarOperationDao(): CalendarOperationDao
    abstract fun calendarOutboxDao(): CalendarOutboxDao
    abstract fun calendarSourceDao(): CalendarSourceDao

    companion object {
        @Volatile
        private var INSTANCE: CalendarDatabase? = null

        fun getDatabase(context: Context): CalendarDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    CalendarDatabase::class.java,
                    "calendar.db"
                )
                    .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                    .addMigrations(MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11)
                    .build()
                INSTANCE = instance
                instance
            }
        }

        private val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE events ADD COLUMN time_zone TEXT NOT NULL DEFAULT 'UTC'")
                db.execSQL("ALTER TABLE events ADD COLUMN calendar_name TEXT NOT NULL DEFAULT 'Personal'")
                db.execSQL("ALTER TABLE events ADD COLUMN attendees TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE events ADD COLUMN reminders TEXT NOT NULL DEFAULT '10'")
            }
        }

        private val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE events ADD COLUMN series_id TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE events ADD COLUMN series_role TEXT NOT NULL DEFAULT 'standalone'")
                db.execSQL("ALTER TABLE events ADD COLUMN original_instance_start INTEGER")
            }
        }

        private val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE events ADD COLUMN conference_url TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE events ADD COLUMN rsvp_status TEXT NOT NULL DEFAULT 'none'")
            }
        }

        private val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS calendar_sources (source_id TEXT NOT NULL, display_name TEXT NOT NULL, color_argb INTEGER NOT NULL, visible INTEGER NOT NULL, resource_version INTEGER NOT NULL, updated_at INTEGER NOT NULL, PRIMARY KEY(source_id))")
            }
        }

        private val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE calendar_sources ADD COLUMN account_name TEXT NOT NULL DEFAULT 'DynamicWorld'")
                db.execSQL("UPDATE calendar_sources SET account_name = 'On this device' WHERE source_id = 'manual'")
                db.execSQL("UPDATE calendar_sources SET account_name = 'Connected apps' WHERE source_id IN ('sms', 'ticketbooking')")
            }
        }

        private val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE events ADD COLUMN location_longitude REAL")
                db.execSQL("ALTER TABLE events ADD COLUMN location_latitude REAL")
                db.execSQL("ALTER TABLE events ADD COLUMN excluded_dates TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE events ADD COLUMN is_all_day INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE events ADD COLUMN identifier TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE events ADD COLUMN event_type TEXT NOT NULL DEFAULT 'NORMAL'")
                db.execSQL("ALTER TABLE calendar_sources ADD COLUMN source_type TEXT NOT NULL DEFAULT 'LOCAL'")
                db.execSQL("ALTER TABLE calendar_sources ADD COLUMN enable_reminder INTEGER NOT NULL DEFAULT 1")
                db.execSQL("UPDATE calendar_sources SET source_type = 'EMAIL' WHERE source_id = 'email'")
            }
        }
        private val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE calendar_operations ADD COLUMN observed_at_ms INTEGER NOT NULL DEFAULT 0")
            }
        }
    }
}
