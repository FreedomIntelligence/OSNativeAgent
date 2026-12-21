package com.dynamicworld.hotelbooking.database

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.dynamicworld.hotelbooking.database.entities.*
import com.dynamicworld.hotelbooking.database.daos.*

@Database(
    entities = [
        Hotel::class,
        Booking::class,
        ScopedHandle::class,
        AuditEvent::class,
        AppRuntimeState::class,
        FormDraft::class,
        HotelOperationRecord::class,
        HotelOutboxRecord::class,
        HotelReview::class,
        RoomOffer::class,
        SavedHotelState::class,
        HotelAlertSubscription::class,
        HotelMapState::class,
        RoomNightInventory::class,
    ],
    version = 15,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun hotelDao(): HotelDao
    abstract fun bookingDao(): BookingDao
    abstract fun scopedHandleDao(): ScopedHandleDao
    abstract fun auditEventDao(): AuditEventDao
    abstract fun appRuntimeStateDao(): AppRuntimeStateDao
    abstract fun formDraftDao(): FormDraftDao
    abstract fun hotelOperationDao(): HotelOperationDao
    abstract fun hotelOutboxDao(): HotelOutboxDao
    abstract fun hotelReviewDao(): HotelReviewDao
    abstract fun roomOfferDao(): RoomOfferDao
    abstract fun savedHotelStateDao(): SavedHotelStateDao
    abstract fun hotelAlertSubscriptionDao(): HotelAlertSubscriptionDao
    abstract fun hotelMapStateDao(): HotelMapStateDao
    abstract fun roomNightInventoryDao(): RoomNightInventoryDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        fun getDatabase(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "hotelbooking.db"
                )
                    .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                    .addMigrations(MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12, MIGRATION_12_13, MIGRATION_13_14, MIGRATION_14_15)
                    .build()
                INSTANCE = instance
                instance
            }
        }

        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE bookings ADD COLUMN resource_version INTEGER NOT NULL DEFAULT 1"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_bookings_hotel_id ON bookings(hotel_id)"
                )
                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS hotel_operations (
                        operation_id TEXT NOT NULL,
                        operation_type TEXT NOT NULL,
                        booking_id INTEGER NOT NULL,
                        request_fingerprint TEXT NOT NULL,
                        status TEXT NOT NULL,
                        before_version INTEGER NOT NULL,
                        after_version INTEGER NOT NULL,
                        receipt_json TEXT NOT NULL,
                        timestamp INTEGER NOT NULL,
                        PRIMARY KEY(operation_id)
                    )"""
                )
                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS hotel_outbox (
                        operation_id TEXT NOT NULL,
                        effect_type TEXT NOT NULL,
                        object_handle TEXT NOT NULL,
                        summary TEXT NOT NULL,
                        source TEXT NOT NULL,
                        status TEXT NOT NULL,
                        attempts INTEGER NOT NULL,
                        last_error TEXT NOT NULL,
                        created_at INTEGER NOT NULL,
                        delivered_at INTEGER NOT NULL,
                        PRIMARY KEY(operation_id)
                    )"""
                )
            }
        }

        private val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE bookings ADD COLUMN inventory_reserved INTEGER NOT NULL DEFAULT 0"
                )
            }
        }

        private val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS hotel_reviews (review_id TEXT NOT NULL PRIMARY KEY, hotel_id INTEGER NOT NULL, author TEXT NOT NULL, rating REAL NOT NULL, title TEXT NOT NULL, body TEXT NOT NULL, traveler_type TEXT NOT NULL, stay_date TEXT NOT NULL, verified_stay INTEGER NOT NULL, helpful_count INTEGER NOT NULL, created_at INTEGER NOT NULL)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_hotel_reviews_hotel_id ON hotel_reviews(hotel_id)")
            }
        }

        private val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS room_offers (room_id TEXT NOT NULL PRIMARY KEY, hotel_id INTEGER NOT NULL, name TEXT NOT NULL, bed_config TEXT NOT NULL, max_guests INTEGER NOT NULL, price_per_night REAL NOT NULL, available_units INTEGER NOT NULL, breakfast_included INTEGER NOT NULL, cancellation_policy TEXT NOT NULL, amenity_summary TEXT NOT NULL, photo_key TEXT NOT NULL, resource_version INTEGER NOT NULL, updated_at INTEGER NOT NULL, FOREIGN KEY(hotel_id) REFERENCES hotels(hotel_id) ON DELETE CASCADE)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_room_offers_hotel_id ON room_offers(hotel_id)")
                db.execSQL("ALTER TABLE bookings ADD COLUMN room_id TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE bookings ADD COLUMN room_name TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE bookings ADD COLUMN room_bed_config TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE bookings ADD COLUMN room_max_guests INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE bookings ADD COLUMN room_rate_per_night REAL NOT NULL DEFAULT 0")
                // Preserve a usable product after an in-place v6 -> v7 upgrade. RESET will
                // replace these rows with logical-time seeded equivalents for benchmark runs.
                db.execSQL("""INSERT OR IGNORE INTO room_offers
                    (room_id, hotel_id, name, bed_config, max_guests, price_per_night,
                     available_units, breakfast_included, cancellation_policy,
                     amenity_summary, photo_key, resource_version, updated_at)
                    SELECT 'room_' || hotel_id || '_standard', hotel_id, 'City King',
                           '1 king bed', 2, price_per_night, available_rooms, 0,
                           'Free cancellation until 24 hours before check-in',
                           'Wi-Fi · Work desk · City view', 'standard', 1, 0
                    FROM hotels""")
                db.execSQL("""INSERT OR IGNORE INTO room_offers
                    (room_id, hotel_id, name, bed_config, max_guests, price_per_night,
                     available_units, breakfast_included, cancellation_policy,
                     amenity_summary, photo_key, resource_version, updated_at)
                    SELECT 'room_' || hotel_id || '_deluxe', hotel_id, 'Deluxe Twin',
                           '2 queen beds', 4, price_per_night + 54.0,
                           CASE WHEN available_rooms / 2 < 1 THEN 1 ELSE available_rooms / 2 END,
                           1, 'Free cancellation until 6 PM the day before arrival',
                           'High floor · Lounge chair · Premium bath', 'deluxe', 1, 0
                    FROM hotels""")
            }
        }

        private val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE form_drafts ADD COLUMN room_id TEXT")
                db.execSQL("ALTER TABLE form_drafts ADD COLUMN check_in_date TEXT")
                db.execSQL("ALTER TABLE form_drafts ADD COLUMN check_out_date TEXT")
                db.execSQL("ALTER TABLE form_drafts ADD COLUMN num_guests INTEGER")
                db.execSQL("ALTER TABLE form_drafts ADD COLUMN num_rooms INTEGER")
            }
        }

        private val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Hotel.available_rooms is the aggregate available stock; partition it
                // across canonical SKUs instead of duplicating it in every room row.
                db.execSQL("""UPDATE room_offers SET available_units =
                    CASE WHEN photo_key = 'deluxe'
                         THEN (SELECT available_rooms / 3 FROM hotels WHERE hotels.hotel_id = room_offers.hotel_id)
                         ELSE (SELECT available_rooms - available_rooms / 3 FROM hotels WHERE hotels.hotel_id = room_offers.hotel_id)
                    END""")
            }
        }

        private val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS saved_hotels (hotel_id INTEGER NOT NULL, saved INTEGER NOT NULL, resource_version INTEGER NOT NULL, updated_at INTEGER NOT NULL, PRIMARY KEY(hotel_id))")
                db.execSQL("CREATE TABLE IF NOT EXISTS hotel_map_state (state_id INTEGER NOT NULL, selected_city TEXT NOT NULL, selected_hotel_id INTEGER, expanded_cluster_id TEXT NOT NULL, resource_version INTEGER NOT NULL, updated_at INTEGER NOT NULL, PRIMARY KEY(state_id))")
                db.execSQL("INSERT OR IGNORE INTO hotel_map_state (state_id, selected_city, selected_hotel_id, expanded_cluster_id, resource_version, updated_at) VALUES (1, '', NULL, '', 1, 0)")
            }
        }

        private val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Property imagery is canonical data, not a UI row-position guess.
                db.execSQL("ALTER TABLE hotels ADD COLUMN photo_key TEXT NOT NULL DEFAULT 'standard'")
            }
        }

        private val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // v11 represented every reservation by decrementing aggregate
                // Hotel/RoomOffer rows. v12 moves reservation truth into exact
                // stay nights, so first restore the old live reservations to
                // the catalogue exactly once during this version transition.
                db.execSQL("""UPDATE hotels SET available_rooms = available_rooms +
                    COALESCE((SELECT SUM(num_rooms) FROM bookings
                              WHERE bookings.hotel_id = hotels.hotel_id
                                AND bookings.inventory_reserved = 1), 0),
                    is_available = CASE WHEN available_rooms +
                    COALESCE((SELECT SUM(num_rooms) FROM bookings
                              WHERE bookings.hotel_id = hotels.hotel_id
                                AND bookings.inventory_reserved = 1), 0) > 0
                    THEN 1 ELSE is_available END""")
                db.execSQL("""UPDATE room_offers SET available_units = available_units +
                    COALESCE((SELECT SUM(num_rooms) FROM bookings
                              WHERE bookings.room_id = room_offers.room_id
                                AND bookings.inventory_reserved = 1), 0),
                    resource_version = resource_version + 1""")
                db.execSQL("CREATE TABLE IF NOT EXISTS room_night_inventory (room_id TEXT NOT NULL, stay_date TEXT NOT NULL, nightly_rate REAL NOT NULL, capacity_units INTEGER NOT NULL, available_units INTEGER NOT NULL, resource_version INTEGER NOT NULL, updated_at INTEGER NOT NULL, PRIMARY KEY(room_id, stay_date), FOREIGN KEY(room_id) REFERENCES room_offers(room_id) ON DELETE CASCADE)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_room_night_inventory_room_id ON room_night_inventory(room_id)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_room_night_inventory_stay_date ON room_night_inventory(stay_date)")
            }
        }

        private val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Replace presentation-tier labels (modern/budget/standard) with
                // stable property identities. Existing installs retain the same
                // hotel and room rows; only their canonical visual keys change.
                db.execSQL("""UPDATE hotels SET photo_key = CASE
                    WHEN lower(name) LIKE '%grand bund%' OR lower(name) LIKE '%grand hotel%'
                        THEN 'property_grand_bund'
                    WHEN lower(name) LIKE '%riverside%' OR lower(name) LIKE '%beach%'
                        THEN 'property_riverside_garden'
                    WHEN lower(name) LIKE '%metro%' OR lower(name) LIKE '%mountain%'
                        THEN 'property_metro_budget'
                    WHEN lower(name) LIKE '%airport%'
                        THEN 'property_airport_garden'
                    WHEN photo_key = 'budget' THEN 'property_metro_budget'
                    WHEN photo_key = 'modern' AND ((hotel_id - 1) % 4) = 1
                        THEN 'property_riverside_garden'
                    WHEN photo_key = 'modern' THEN 'property_grand_bund'
                    WHEN ((hotel_id - 1) % 4) = 1 THEN 'property_riverside_garden'
                    WHEN ((hotel_id - 1) % 4) = 2 THEN 'property_metro_budget'
                    WHEN ((hotel_id - 1) % 4) = 3 THEN 'property_airport_garden'
                    ELSE 'property_grand_bund' END""")
                db.execSQL("""UPDATE room_offers SET photo_key =
                    (SELECT photo_key FROM hotels WHERE hotels.hotel_id = room_offers.hotel_id)
                    || '_room_' || CASE
                        WHEN lower(room_id) LIKE '%deluxe' OR lower(name) LIKE '%deluxe%'
                            THEN 'deluxe'
                        ELSE 'standard' END,
                    resource_version = resource_version + 1""")
            }
        }

        private val MIGRATION_14_15 = object : Migration(14, 15) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Existing favorites stay saved; notification preferences start off.
                db.execSQL("CREATE TABLE IF NOT EXISTS hotel_alert_subscriptions (hotel_id INTEGER NOT NULL, enabled INTEGER NOT NULL, resource_version INTEGER NOT NULL, updated_at INTEGER NOT NULL, PRIMARY KEY(hotel_id))")
            }
        }

        private val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE bookings ADD COLUMN payment_id TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE bookings ADD COLUMN payment_receipt_id TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE bookings ADD COLUMN payment_result_version INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE bookings ADD COLUMN payment_result_idempotency_key TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE bookings ADD COLUMN settled_amount REAL NOT NULL DEFAULT 0")
            }
        }
    }
}
