package com.dynamicworld.payment.database

import android.content.Context
import androidx.room.migration.Migration
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import com.dynamicworld.payment.database.entities.*
import com.dynamicworld.payment.database.daos.*

@Database(
    entities = [
        PendingPayment::class,
        PaymentMethod::class,
        Payment::class,
        ScopedHandle::class,
        AuditEvent::class,
        AppRuntimeState::class,
        OperationReceipt::class,
    ],
    version = 6,
    exportSchema = false
)
abstract class PaymentDatabase : RoomDatabase() {
    abstract fun pendingPaymentDao(): PendingPaymentDao
    abstract fun paymentMethodDao(): PaymentMethodDao
    abstract fun paymentDao(): PaymentDao
    abstract fun scopedHandleDao(): ScopedHandleDao
    abstract fun auditEventDao(): AuditEventDao
    abstract fun appRuntimeStateDao(): AppRuntimeStateDao
    abstract fun operationReceiptDao(): OperationReceiptDao

    companion object {
        @Volatile
        private var INSTANCE: PaymentDatabase? = null

        fun getDatabase(context: Context): PaymentDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    PaymentDatabase::class.java,
                    "payment.db"
                )
                    .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                    .addMigrations(MIGRATION_4_5, MIGRATION_5_6)
                    .fallbackToDestructiveMigration()
                    .build()
                INSTANCE = instance
                instance
            }
        }

        private val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE pending_payments ADD COLUMN order_summary TEXT NOT NULL DEFAULT ''")
            }
        }

        private val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE payment_methods ADD COLUMN version INTEGER NOT NULL DEFAULT 1"
                )
                db.execSQL(
                    "ALTER TABLE payment_methods ADD COLUMN updated_at INTEGER NOT NULL DEFAULT 0"
                )
                db.execSQL(
                    "UPDATE payment_methods SET updated_at = created_at WHERE updated_at = 0"
                )
            }
        }
    }
}
