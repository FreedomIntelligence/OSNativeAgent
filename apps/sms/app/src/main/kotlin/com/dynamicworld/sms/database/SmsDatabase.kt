package com.dynamicworld.sms.database

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.dynamicworld.sms.database.entities.*
import com.dynamicworld.sms.database.daos.*

@Database(
    entities = [
        Message::class,
        ScopedHandle::class,
        AuditEvent::class,
        AppRuntimeState::class,
        SmsInjectionRecord::class,
        ConversationProfile::class,
    ],
    version = 11,
    exportSchema = false
)
abstract class SmsDatabase : RoomDatabase() {
    abstract fun messageDao(): MessageDao
    abstract fun scopedHandleDao(): ScopedHandleDao
    abstract fun auditEventDao(): AuditEventDao
    abstract fun appRuntimeStateDao(): AppRuntimeStateDao
    abstract fun smsInjectionDao(): SmsInjectionDao
    abstract fun conversationProfileDao(): ConversationProfileDao

    companion object {
        @Volatile
        private var INSTANCE: SmsDatabase? = null

        fun getDatabase(context: Context): SmsDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    SmsDatabase::class.java,
                    "sms.db"
                )
                    .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                    .addMigrations(MIGRATION_9_10, MIGRATION_10_11)
                    .build()
                INSTANCE = instance
                instance
            }
        }

        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE messages ADD COLUMN sender_address TEXT NOT NULL DEFAULT ''"
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS conversation_profiles (
                        thread_id TEXT NOT NULL PRIMARY KEY,
                        title TEXT NOT NULL,
                        participant_addresses TEXT NOT NULL,
                        resource_version INTEGER NOT NULL,
                        created_at INTEGER NOT NULL,
                        updated_at INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    INSERT OR IGNORE INTO conversation_profiles (
                        thread_id, title, participant_addresses,
                        resource_version, created_at, updated_at
                    )
                    SELECT thread_id, '', address, 1, MIN(created_at), MAX(updated_at)
                    FROM messages
                    GROUP BY thread_id
                    """.trimIndent()
                )
            }
        }

        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE messages ADD COLUMN entity_reference TEXT NOT NULL DEFAULT ''"
                )
            }
        }
    }
}
