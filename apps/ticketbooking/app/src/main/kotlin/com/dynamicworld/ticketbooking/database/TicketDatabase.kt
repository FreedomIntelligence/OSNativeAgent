package com.dynamicworld.ticketbooking.database

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import com.dynamicworld.ticketbooking.database.entities.*
import com.dynamicworld.ticketbooking.database.daos.*

@Database(
    entities = [
        Trip::class,
        TicketOrder::class,
        ScopedHandle::class,
        AuditEvent::class,
        AppRuntimeState::class,
        TravelerProfile::class,
        OrderTraveler::class,
        DisruptionCase::class,
        FlightWatch::class
    ],
    version = 12,
    exportSchema = false
)
abstract class TicketDatabase : RoomDatabase() {
    abstract fun flightWatchDao(): FlightWatchDao
    abstract fun tripDao(): TripDao
    abstract fun ticketOrderDao(): TicketOrderDao
    abstract fun scopedHandleDao(): ScopedHandleDao
    abstract fun auditEventDao(): AuditEventDao
    abstract fun appRuntimeStateDao(): AppRuntimeStateDao
    abstract fun travelerProfileDao(): TravelerProfileDao
    abstract fun orderTravelerDao(): OrderTravelerDao
    abstract fun disruptionCaseDao(): DisruptionCaseDao

    companion object {
        @Volatile
        private var INSTANCE: TicketDatabase? = null

        fun getDatabase(context: Context): TicketDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    TicketDatabase::class.java,
                    "ticketbooking.db"
                )
                    .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                    .addMigrations(MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12)
                    .build()
                INSTANCE = instance
                instance
            }
        }

        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE trips ADD COLUMN arrival_terminal TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE trips ADD COLUMN fare_brand TEXT NOT NULL DEFAULT 'Standard'")
                db.execSQL("ALTER TABLE trips ADD COLUMN baggage_policy TEXT NOT NULL DEFAULT 'Personal item and cabin bag included'")
                db.execSQL("ALTER TABLE trips ADD COLUMN change_policy TEXT NOT NULL DEFAULT 'Changes permitted before departure; fare difference may apply'")
                db.execSQL("ALTER TABLE trips ADD COLUMN refund_policy TEXT NOT NULL DEFAULT 'Refundable before departure according to carrier rules'")
                db.execSQL("ALTER TABLE ticket_orders ADD COLUMN document_type TEXT NOT NULL DEFAULT 'not_provided'")
                db.execSQL("ALTER TABLE ticket_orders ADD COLUMN document_last4 TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE ticket_orders ADD COLUMN contact_email TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE ticket_orders ADD COLUMN baggage_selection TEXT NOT NULL DEFAULT 'cabin_bag'")
                db.execSQL("ALTER TABLE ticket_orders ADD COLUMN fare_policy_acknowledged INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE ticket_orders ADD COLUMN quote_resource_version INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE ticket_orders ADD COLUMN fare_brand_snapshot TEXT NOT NULL DEFAULT 'Standard'")
                db.execSQL("ALTER TABLE ticket_orders ADD COLUMN baggage_policy_snapshot TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE ticket_orders ADD COLUMN change_policy_snapshot TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE ticket_orders ADD COLUMN refund_policy_snapshot TEXT NOT NULL DEFAULT ''")
            }
        }

        private val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS traveler_profiles (traveler_id TEXT NOT NULL, name TEXT NOT NULL, document_type TEXT NOT NULL, document_last4 TEXT NOT NULL, contact_email TEXT NOT NULL, seat_preference TEXT NOT NULL, baggage_preference TEXT NOT NULL, loyalty_label TEXT NOT NULL, updated_at INTEGER NOT NULL, PRIMARY KEY(traveler_id))")
            }
        }

        private val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS disruption_cases (case_id TEXT NOT NULL, order_id TEXT NOT NULL, original_trip_id TEXT NOT NULL, reason TEXT NOT NULL, original_resource_version INTEGER NOT NULL, status TEXT NOT NULL, selected_trip_id TEXT NOT NULL, opened_at INTEGER NOT NULL, updated_at INTEGER NOT NULL, PRIMARY KEY(case_id))")
            }
        }

        private val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE ticket_orders ADD COLUMN unit_price REAL NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE ticket_orders ADD COLUMN traveler_count INTEGER NOT NULL DEFAULT 1")
                db.execSQL("UPDATE ticket_orders SET unit_price = price WHERE unit_price = 0")
                db.execSQL("CREATE TABLE IF NOT EXISTS order_travelers (traveler_snapshot_id TEXT NOT NULL, order_id TEXT NOT NULL, position INTEGER NOT NULL, profile_id TEXT NOT NULL DEFAULT '', name TEXT NOT NULL, document_type TEXT NOT NULL, document_last4 TEXT NOT NULL, seat_preference TEXT NOT NULL, baggage_selection TEXT NOT NULL, loyalty_label TEXT NOT NULL DEFAULT '', created_at INTEGER NOT NULL, PRIMARY KEY(traveler_snapshot_id))")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_order_travelers_order_id_position ON order_travelers(order_id, position)")
                db.execSQL("INSERT OR IGNORE INTO order_travelers (traveler_snapshot_id, order_id, position, profile_id, name, document_type, document_last4, seat_preference, baggage_selection, loyalty_label, created_at) SELECT 'traveler_snapshot_' || order_id || '_1', order_id, 1, '', passenger, document_type, document_last4, seat_preference, baggage_selection, '', created_at FROM ticket_orders")
            }
        }

        val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                // Preserve old records. A four-character suffix cannot reconstruct a full credential.
                listOf("traveler_profiles", "ticket_orders", "order_travelers").forEach { table ->
                    db.execSQL("ALTER TABLE $table ADD COLUMN document_number TEXT NOT NULL DEFAULT ''")
                }
            }
        }

        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                listOf("service_number", "origin_station", "destination_station")
                    .forEach { db.execSQL("ALTER TABLE trips ADD COLUMN $it TEXT NOT NULL DEFAULT ''") }
            }
        }

        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE trips ADD COLUMN fare_options_json TEXT NOT NULL DEFAULT ''")
                db.execSQL("UPDATE trips SET fare_options_json = ? WHERE mode = 'flight'", arrayOf(com.dynamicworld.ticketbooking.domain.FlightFarePolicy.initialCatalog("flight")))
                db.execSQL("ALTER TABLE ticket_orders ADD COLUMN fare_quote_json TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE ticket_orders ADD COLUMN booking_request_id TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE ticket_orders ADD COLUMN booking_request_fingerprint TEXT NOT NULL DEFAULT ''")
            }
        }

        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS flight_watches (trip_id TEXT NOT NULL, flight_date TEXT NOT NULL, created_at INTEGER NOT NULL, PRIMARY KEY(trip_id))")
            }
        }

        private val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE ticket_orders ADD COLUMN payment_id TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE ticket_orders ADD COLUMN payment_receipt_id TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE ticket_orders ADD COLUMN payment_result_version INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE ticket_orders ADD COLUMN payment_result_idempotency_key TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE ticket_orders ADD COLUMN settled_amount REAL NOT NULL DEFAULT 0")
            }
        }
    }
}
