package com.dynamicworld.fooddelivery.database

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.dynamicworld.fooddelivery.database.entities.*
import com.dynamicworld.fooddelivery.database.daos.*

@Database(
    entities = [
        Restaurant::class,
        MenuItem::class,
        Order::class,
        OrderItem::class,
        ScopedHandle::class,
        AuditEvent::class,
        AppRuntimeState::class,
        FormDraft::class,
        FoodOperationRecord::class,
        FoodOutboxRecord::class,
        FoodRating::class,
        FoodSupportRequest::class,
        FoodReorderDraft::class,
        FoodReorderDraftItem::class,
        MerchantReview::class,
        DeliveryCourier::class,
        DeliveryAssignment::class,
        DeliveryRoute::class,
        DeliveryLocationSample::class,
    ],
    version = 17,
    exportSchema = false
)
abstract class FoodDeliveryDatabase : RoomDatabase() {
    abstract fun restaurantDao(): RestaurantDao
    abstract fun menuItemDao(): MenuItemDao
    abstract fun orderDao(): OrderDao
    abstract fun orderItemDao(): OrderItemDao
    abstract fun scopedHandleDao(): ScopedHandleDao
    abstract fun auditEventDao(): AuditEventDao
    abstract fun appRuntimeStateDao(): AppRuntimeStateDao
    abstract fun formDraftDao(): FormDraftDao
    abstract fun foodOperationDao(): FoodOperationDao
    abstract fun foodOutboxDao(): FoodOutboxDao
    abstract fun foodRatingDao(): FoodRatingDao
    abstract fun foodSupportRequestDao(): FoodSupportRequestDao
    abstract fun foodReorderDraftDao(): FoodReorderDraftDao
    abstract fun foodReorderDraftItemDao(): FoodReorderDraftItemDao
    abstract fun merchantReviewDao(): MerchantReviewDao
    abstract fun deliveryCourierDao(): DeliveryCourierDao
    abstract fun deliveryAssignmentDao(): DeliveryAssignmentDao
    abstract fun deliveryRouteDao(): DeliveryRouteDao
    abstract fun deliveryLocationSampleDao(): DeliveryLocationSampleDao

    companion object {
        @Volatile
        private var INSTANCE: FoodDeliveryDatabase? = null

        fun getDatabase(context: Context): FoodDeliveryDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    FoodDeliveryDatabase::class.java,
                    "fooddelivery.db"
                )
                    .addMigrations(MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12, MIGRATION_12_13, MIGRATION_13_14, MIGRATION_14_15, MIGRATION_15_16, MIGRATION_16_17)
                    .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                    .fallbackToDestructiveMigration()
                    .build()
                INSTANCE = instance
                instance
            }
        }

        private val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE orders ADD COLUMN tip REAL NOT NULL DEFAULT 0")
            }
        }

        private val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS food_ratings (rating_id TEXT NOT NULL PRIMARY KEY, order_id INTEGER NOT NULL, restaurant_id INTEGER NOT NULL, stars INTEGER NOT NULL, comment TEXT NOT NULL, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL, FOREIGN KEY(order_id) REFERENCES orders(order_id) ON DELETE CASCADE)")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_food_ratings_order_id ON food_ratings(order_id)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_food_ratings_restaurant_id ON food_ratings(restaurant_id)")
            }
        }

        private val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS food_support_requests (support_id TEXT NOT NULL PRIMARY KEY, order_id INTEGER NOT NULL, topic TEXT NOT NULL, message TEXT NOT NULL, status TEXT NOT NULL, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL, FOREIGN KEY(order_id) REFERENCES orders(order_id) ON DELETE CASCADE)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_food_support_requests_order_id ON food_support_requests(order_id)")
            }
        }

        private val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS food_reorder_drafts (draft_id TEXT NOT NULL PRIMARY KEY, source_order_id INTEGER NOT NULL, restaurant_id INTEGER NOT NULL, delivery_address TEXT NOT NULL, status TEXT NOT NULL, conflict_summary TEXT NOT NULL, current_subtotal REAL NOT NULL, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL, FOREIGN KEY(source_order_id) REFERENCES orders(order_id) ON DELETE CASCADE)")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_food_reorder_drafts_source_order_id ON food_reorder_drafts(source_order_id)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_food_reorder_drafts_restaurant_id ON food_reorder_drafts(restaurant_id)")
            }
        }

        private val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS food_reorder_draft_items (draft_item_id TEXT NOT NULL PRIMARY KEY, draft_id TEXT NOT NULL, menu_item_id INTEGER NOT NULL, quantity INTEGER NOT NULL, original_unit_price REAL NOT NULL, current_unit_price REAL NOT NULL, special_instructions TEXT NOT NULL, availability TEXT NOT NULL, FOREIGN KEY(draft_id) REFERENCES food_reorder_drafts(draft_id) ON DELETE CASCADE)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_food_reorder_draft_items_draft_id ON food_reorder_draft_items(draft_id)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_food_reorder_draft_items_menu_item_id ON food_reorder_draft_items(menu_item_id)")
            }
        }

        private val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS merchant_reviews (review_id TEXT NOT NULL PRIMARY KEY, restaurant_id INTEGER NOT NULL, author_name TEXT NOT NULL, stars INTEGER NOT NULL, comment TEXT NOT NULL, verified_order INTEGER NOT NULL DEFAULT 1, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL, resource_version INTEGER NOT NULL DEFAULT 1, FOREIGN KEY(restaurant_id) REFERENCES restaurants(restaurant_id) ON DELETE CASCADE)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_merchant_reviews_restaurant_id ON merchant_reviews(restaurant_id)")
            }
        }

        private val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS delivery_couriers (courier_id TEXT NOT NULL PRIMARY KEY, display_name TEXT NOT NULL, vehicle_type TEXT NOT NULL, rating REAL NOT NULL, completed_deliveries INTEGER NOT NULL, avatar_key TEXT NOT NULL, fictional_profile INTEGER NOT NULL DEFAULT 1, resource_version INTEGER NOT NULL DEFAULT 1, updated_at INTEGER NOT NULL)")
                db.execSQL("CREATE TABLE IF NOT EXISTS delivery_assignments (assignment_id TEXT NOT NULL PRIMARY KEY, order_id INTEGER NOT NULL, courier_id TEXT NOT NULL, route_id TEXT NOT NULL, status TEXT NOT NULL, assigned_at INTEGER NOT NULL, picked_up_at INTEGER NOT NULL DEFAULT 0, completed_at INTEGER NOT NULL DEFAULT 0, resource_version INTEGER NOT NULL DEFAULT 1, updated_at INTEGER NOT NULL, FOREIGN KEY(order_id) REFERENCES orders(order_id) ON DELETE CASCADE, FOREIGN KEY(courier_id) REFERENCES delivery_couriers(courier_id) ON DELETE RESTRICT)")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_delivery_assignments_order_id ON delivery_assignments(order_id)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_delivery_assignments_courier_id ON delivery_assignments(courier_id)")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_delivery_assignments_route_id ON delivery_assignments(route_id)")
                db.execSQL("CREATE TABLE IF NOT EXISTS delivery_routes (route_id TEXT NOT NULL PRIMARY KEY, assignment_id TEXT NOT NULL, origin_label TEXT NOT NULL, destination_label TEXT NOT NULL, distance_m INTEGER NOT NULL, planned_duration_s INTEGER NOT NULL, traffic_level TEXT NOT NULL, eta_at INTEGER NOT NULL, current_sample_sequence INTEGER NOT NULL DEFAULT -1, current_progress REAL NOT NULL DEFAULT 0, current_latitude REAL NOT NULL DEFAULT 0, current_longitude REAL NOT NULL DEFAULT 0, resource_version INTEGER NOT NULL DEFAULT 1, updated_at INTEGER NOT NULL, FOREIGN KEY(assignment_id) REFERENCES delivery_assignments(assignment_id) ON DELETE CASCADE)")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_delivery_routes_assignment_id ON delivery_routes(assignment_id)")
                db.execSQL("CREATE TABLE IF NOT EXISTS delivery_location_samples (sample_id TEXT NOT NULL PRIMARY KEY, route_id TEXT NOT NULL, sequence INTEGER NOT NULL, latitude REAL NOT NULL, longitude REAL NOT NULL, progress REAL NOT NULL, speed_mps REAL NOT NULL, traffic_level TEXT NOT NULL, eta_at INTEGER NOT NULL, recorded_at INTEGER NOT NULL, source TEXT NOT NULL DEFAULT 'synthetic_scenario', resource_version INTEGER NOT NULL DEFAULT 1, FOREIGN KEY(route_id) REFERENCES delivery_routes(route_id) ON DELETE CASCADE)")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_delivery_location_samples_route_id_sequence ON delivery_location_samples(route_id, sequence)")
            }
        }

        private val MIGRATION_14_15 = object : Migration(14, 15) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE restaurants ADD COLUMN image_role TEXT NOT NULL DEFAULT 'rice_bowl'")
                db.execSQL("ALTER TABLE menu_items ADD COLUMN image_role TEXT NOT NULL DEFAULT 'rice_bowl'")
            }
        }

        private val MIGRATION_16_17 = object : Migration(16, 17) {
            override fun migrate(db: SupportSQLiteDatabase) {
                for (column in listOf("delivery_window_start_at", "delivery_window_end_at", "order_cutoff_at")) {
                    db.execSQL("ALTER TABLE restaurants ADD COLUMN $column INTEGER NOT NULL DEFAULT 0")
                }
                for (column in listOf("estimated_delivery_start_at", "estimated_delivery_end_at")) {
                    db.execSQL("ALTER TABLE orders ADD COLUMN $column INTEGER NOT NULL DEFAULT 0")
                }
                // Freeze legacy estimates using the same restaurant duration on every surface.
                db.execSQL("UPDATE orders SET estimated_delivery_start_at = created_at + " +
                    "COALESCE((SELECT delivery_time_min FROM restaurants r WHERE r.restaurant_id = orders.restaurant_id), 30) * 60000")
                db.execSQL("UPDATE orders SET estimated_delivery_end_at = estimated_delivery_start_at + 480000")
                db.execSQL("UPDATE orders SET estimated_delivery_start_at = " +
                    "(SELECT r.eta_at FROM delivery_routes r JOIN delivery_assignments a ON a.assignment_id = r.assignment_id WHERE a.order_id = orders.order_id), " +
                    "estimated_delivery_end_at = (SELECT r.eta_at FROM delivery_routes r JOIN delivery_assignments a ON a.assignment_id = r.assignment_id WHERE a.order_id = orders.order_id) " +
                    "WHERE EXISTS (SELECT 1 FROM delivery_routes r JOIN delivery_assignments a ON a.assignment_id = r.assignment_id WHERE a.order_id = orders.order_id AND r.eta_at > 0)")
                db.execSQL("UPDATE orders SET next_transition_at = MAX(next_transition_at, estimated_delivery_start_at - " +
                    "CASE status WHEN 'confirmed' THEN 720000 WHEN 'preparing' THEN 480000 ELSE 0 END) " +
                    "WHERE next_transition_at > 0 AND status IN ('confirmed', 'preparing', 'out_for_delivery')")
            }
        }

        private val MIGRATION_15_16 = object : Migration(15, 16) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE orders ADD COLUMN payment_receipt_id TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE orders ADD COLUMN payment_result_version INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE orders ADD COLUMN payment_result_idempotency_key TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE orders ADD COLUMN settled_amount REAL NOT NULL DEFAULT 0")
            }
        }
    }
}
