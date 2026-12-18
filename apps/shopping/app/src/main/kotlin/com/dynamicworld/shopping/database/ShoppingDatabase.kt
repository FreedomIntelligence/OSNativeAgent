package com.dynamicworld.shopping.database

import android.content.Context
import androidx.room.*
import androidx.room.migration.Migration
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "products")
data class Product(
    @PrimaryKey val sku: String,
    /** Logical product family. Several seller/option variants may share this id. */
    val product_id: String = sku,
    val title: String,
    val brand: String,
    val category: String,
    val seller: String,
    val description: String,
    val price_minor: Long,
    val currency: String = "USD",
    val stock_count: Int,
    val available: Boolean = true,
    val rating: Double = 0.0,
    val delivery_days: Int = 3,
    /** Human-readable variant label, e.g. "Navy / 256 GB". */
    val variant_label: String = "",
    /** Stable JSON object containing selectable options for this SKU. */
    val option_values: String = "{}",
    val resource_version: Int = 1,
    val updated_at: Long = 0,
)

@Entity(tableName = "product_reviews", indices = [Index("sku")])
data class ProductReview(
    @PrimaryKey val review_id: String,
    val sku: String,
    val rating: Int,
    val title: String,
    val body: String,
    val author_label: String,
    val verified_purchase: Boolean = false,
    val media_type: String = "none",
    val created_at: Long,
    val helpful_count: Int = 0,
)

@Entity(
    tableName = "cart_items",
    foreignKeys = [ForeignKey(
        entity = Product::class,
        parentColumns = ["sku"],
        childColumns = ["sku"],
        onDelete = ForeignKey.CASCADE,
    )],
    indices = [Index("sku")],
)
data class CartItem(
    @PrimaryKey val sku: String,
    val quantity: Int,
    val unit_price_minor: Long,
    /** Price/version observed by the user when this line was last acknowledged. */
    val observed_resource_version: Int = 1,
    val added_at: Long,
)

@Entity(tableName = "orders")
data class ShoppingOrder(
    @PrimaryKey val order_id: String,
    val status: String,
    val total_minor: Long,
    val currency: String = "USD",
    val item_summary: String,
    val delivery_address_snapshot: String = "",
    val delivery_option_snapshot: String = "Standard delivery",
    val delivery_fee_minor: Long = 0,
    val delivery_eta_ms: Long = 0,
    val tracking_status: String = "preparing",
    val checkout_id: String = "",
    val payment_id: String = "",
    val payment_receipt_id: String = "",
    val payment_result_version: Long = 0L,
    val payment_result_idempotency_key: String = "",
    val settled_amount_minor: Long = 0L,
    val resource_version: Int = 1,
    val created_at: Long,
    val updated_at: Long,
)

@Entity(
    tableName = "order_lines",
    foreignKeys = [ForeignKey(
        entity = ShoppingOrder::class,
        parentColumns = ["order_id"],
        childColumns = ["order_id"],
        onDelete = ForeignKey.CASCADE,
    )],
    indices = [Index("order_id"), Index("sku")],
)
data class OrderLine(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val order_id: String,
    val sku: String,
    val title_snapshot: String,
    val variant_snapshot: String = "",
    val quantity: Int,
    val unit_price_minor: Long,
    val fulfillment_status: String = "paid",
)

@Entity(tableName = "audit_events")
data class AuditEvent(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val event_type: String,
    val object_handle: String,
    val actor: String,
    val details: String,
    val timestamp: Long,
)

@Entity(tableName = "app_runtime_state")
data class AppRuntimeState(
    @PrimaryKey val key: String,
    val value: String,
    val updated_at: Long,
)

@Entity(tableName = "saved_products")
data class SavedProduct(
    @PrimaryKey val product_id: String,
    val saved_at: Long,
)

@Entity(tableName = "shopping_addresses")
data class ShoppingAddress(
    @PrimaryKey val address_id: String,
    val label: String,
    val recipient: String,
    val line1: String,
    val city_region: String,
    val postal_code: String,
    val delivery_instructions: String = "",
    val is_selected: Boolean = false,
    val is_validated: Boolean = true,
    val updated_at: Long = 0,
)

@Entity(tableName = "delivery_options")
data class DeliveryOption(
    @PrimaryKey val option_id: String,
    val label: String,
    val description: String,
    val fee_minor: Long,
    val eta_days: Int,
    val is_selected: Boolean = false,
    val available: Boolean = true,
    val updated_at: Long = 0,
)

/** Persisted product-discovery state; this survives process recreation. */
@Entity(tableName = "search_preferences")
data class SearchPreference(
    @PrimaryKey val preference_id: String = "current",
    val query: String = "",
    val category: String = "All",
    val availability_filter: String = "Any",
    val sort_mode: String = "Recommended",
    val results_open: Boolean = false,
    val updated_at: Long = 0,
)

@Entity(tableName = "support_requests", indices = [Index("order_id")])
data class SupportRequest(
    @PrimaryKey val support_id: String,
    val order_id: String,
    val topic: String,
    val message: String,
    val status: String = "open",
    val created_at: Long,
    val updated_at: Long,
)

@Dao
interface ProductDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insert(row: Product)
    @Update suspend fun update(row: Product)
    @Query("SELECT * FROM products ORDER BY category, title") suspend fun getAll(): List<Product>
    @Query("SELECT * FROM products ORDER BY category, title") fun observeAll(): Flow<List<Product>>
    @Query("SELECT * FROM products WHERE sku = :sku LIMIT 1") suspend fun get(sku: String): Product?
}

@Dao
interface ProductReviewDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insert(row: ProductReview)
    @Query("SELECT * FROM product_reviews WHERE sku = :sku ORDER BY created_at DESC, review_id") fun observeForSku(sku: String): Flow<List<ProductReview>>
    @Query("SELECT * FROM product_reviews ORDER BY created_at DESC, review_id") fun observeAll(): Flow<List<ProductReview>>
    @Query("SELECT * FROM product_reviews ORDER BY created_at DESC, review_id") suspend fun getAll(): List<ProductReview>
    @Query("DELETE FROM product_reviews") suspend fun deleteAll()
}

@Dao
interface CartDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insert(row: CartItem)
    @Query("SELECT * FROM cart_items ORDER BY added_at") suspend fun getAll(): List<CartItem>
    @Query("SELECT * FROM cart_items ORDER BY added_at") fun observeAll(): Flow<List<CartItem>>
    @Query("SELECT * FROM cart_items WHERE sku = :sku LIMIT 1") suspend fun get(sku: String): CartItem?
    @Query("DELETE FROM cart_items WHERE sku = :sku") suspend fun delete(sku: String)
    @Query("UPDATE cart_items SET quantity = :quantity WHERE sku = :sku") suspend fun setQuantity(sku: String, quantity: Int)
    @Query("DELETE FROM cart_items") suspend fun deleteAll()
}

@Dao
interface OrderDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insert(row: ShoppingOrder)
    @Update suspend fun update(row: ShoppingOrder)
    @Query("SELECT * FROM orders ORDER BY created_at DESC") suspend fun getAll(): List<ShoppingOrder>
    @Query("SELECT * FROM orders ORDER BY created_at DESC") fun observeAll(): Flow<List<ShoppingOrder>>
    @Query("SELECT * FROM orders WHERE order_id = :orderId LIMIT 1") suspend fun get(orderId: String): ShoppingOrder?
}

@Dao
interface OrderLineDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insert(row: OrderLine)
    @Query("SELECT * FROM order_lines WHERE order_id = :orderId ORDER BY id") suspend fun getForOrder(orderId: String): List<OrderLine>
    @Query("SELECT * FROM order_lines ORDER BY id") suspend fun getAll(): List<OrderLine>
    @Query("SELECT * FROM order_lines ORDER BY id") fun observeAll(): Flow<List<OrderLine>>
    @Query("UPDATE order_lines SET fulfillment_status = :status WHERE order_id = :orderId") suspend fun setFulfillmentStatus(orderId: String, status: String)
}

@Dao
interface AuditDao {
    @Insert suspend fun insert(row: AuditEvent)
    @Query("SELECT * FROM audit_events ORDER BY timestamp, id") suspend fun getAll(): List<AuditEvent>
}

@Dao
interface RuntimeDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insert(row: AppRuntimeState)
    @Query("SELECT * FROM app_runtime_state WHERE key = :key LIMIT 1") suspend fun get(key: String): AppRuntimeState?
    @Query("SELECT * FROM app_runtime_state ORDER BY key") suspend fun getAll(): List<AppRuntimeState>
    @Query("DELETE FROM app_runtime_state WHERE key = :key") suspend fun delete(key: String)
}

@Dao
interface SavedProductDao {
    @Query("SELECT * FROM saved_products ORDER BY saved_at DESC") suspend fun getAll(): List<SavedProduct>
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insert(row: SavedProduct)
    @Query("DELETE FROM saved_products WHERE product_id = :productId") suspend fun delete(productId: String)
    @Query("SELECT * FROM saved_products ORDER BY saved_at DESC") fun observeAll(): Flow<List<SavedProduct>>
}

@Dao
interface ShoppingAddressDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insert(row: ShoppingAddress)
    @Query("SELECT * FROM shopping_addresses ORDER BY is_selected DESC, label, address_id") fun observeAll(): Flow<List<ShoppingAddress>>
    @Query("SELECT * FROM shopping_addresses ORDER BY is_selected DESC, label, address_id") suspend fun getAll(): List<ShoppingAddress>
    @Query("SELECT * FROM shopping_addresses WHERE is_selected = 1 LIMIT 1") suspend fun getSelected(): ShoppingAddress?
    @Query("UPDATE shopping_addresses SET is_selected = CASE WHEN address_id = :addressId THEN 1 ELSE 0 END, updated_at = :updatedAt") suspend fun select(addressId: String, updatedAt: Long)
}

@Dao
interface DeliveryOptionDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insert(row: DeliveryOption)
    @Query("SELECT * FROM delivery_options ORDER BY fee_minor, eta_days, option_id") fun observeAll(): Flow<List<DeliveryOption>>
    @Query("SELECT * FROM delivery_options ORDER BY fee_minor, eta_days, option_id") suspend fun getAll(): List<DeliveryOption>
    @Query("SELECT * FROM delivery_options WHERE is_selected = 1 AND available = 1 LIMIT 1") suspend fun getSelected(): DeliveryOption?
    @Query("UPDATE delivery_options SET is_selected = CASE WHEN option_id = :optionId AND available = 1 THEN 1 ELSE 0 END, updated_at = :updatedAt") suspend fun select(optionId: String, updatedAt: Long)
}

@Dao
interface SearchPreferenceDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insert(row: SearchPreference)
    @Query("SELECT * FROM search_preferences WHERE preference_id = 'current' LIMIT 1") fun observeCurrent(): Flow<SearchPreference?>
    @Query("SELECT * FROM search_preferences WHERE preference_id = 'current' LIMIT 1") suspend fun getCurrent(): SearchPreference?
}

@Dao
interface SupportRequestDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insert(row: SupportRequest)
    @Query("SELECT * FROM support_requests ORDER BY created_at DESC") fun observeAll(): Flow<List<SupportRequest>>
    @Query("SELECT * FROM support_requests ORDER BY created_at DESC") suspend fun getAll(): List<SupportRequest>
    @Query("SELECT * FROM support_requests WHERE order_id = :orderId ORDER BY created_at DESC") fun observeForOrder(orderId: String): Flow<List<SupportRequest>>
    @Query("SELECT * FROM support_requests WHERE support_id = :supportId LIMIT 1") suspend fun get(supportId: String): SupportRequest?
}

@Database(
    entities = [Product::class, ProductReview::class, CartItem::class, ShoppingOrder::class, OrderLine::class, AuditEvent::class, AppRuntimeState::class, SavedProduct::class, ShoppingAddress::class, DeliveryOption::class, SearchPreference::class, SupportRequest::class],
    version = 7,
    exportSchema = false,
)
abstract class ShoppingDatabase : RoomDatabase() {
    abstract fun productDao(): ProductDao
    abstract fun productReviewDao(): ProductReviewDao
    abstract fun cartDao(): CartDao
    abstract fun orderDao(): OrderDao
    abstract fun orderLineDao(): OrderLineDao
    abstract fun auditDao(): AuditDao
    abstract fun runtimeDao(): RuntimeDao
    abstract fun savedProductDao(): SavedProductDao
    abstract fun shoppingAddressDao(): ShoppingAddressDao
    abstract fun deliveryOptionDao(): DeliveryOptionDao
    abstract fun searchPreferenceDao(): SearchPreferenceDao
    abstract fun supportRequestDao(): SupportRequestDao

    companion object {
        @Volatile private var instance: ShoppingDatabase? = null
        fun get(context: Context): ShoppingDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(
                context.applicationContext,
                ShoppingDatabase::class.java,
                "shopping.db",
            ).addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7)
                .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING).build().also { instance = it }
        }

        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(database: androidx.sqlite.db.SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE products ADD COLUMN product_id TEXT NOT NULL DEFAULT ''")
                database.execSQL("ALTER TABLE products ADD COLUMN variant_label TEXT NOT NULL DEFAULT ''")
                database.execSQL("ALTER TABLE products ADD COLUMN option_values TEXT NOT NULL DEFAULT '{}'")
                database.execSQL("UPDATE products SET product_id = sku WHERE product_id = ''")
                database.execSQL("ALTER TABLE cart_items ADD COLUMN observed_resource_version INTEGER NOT NULL DEFAULT 1")
                database.execSQL("CREATE TABLE IF NOT EXISTS order_lines (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, order_id TEXT NOT NULL, sku TEXT NOT NULL, title_snapshot TEXT NOT NULL, variant_snapshot TEXT NOT NULL DEFAULT '', quantity INTEGER NOT NULL, unit_price_minor INTEGER NOT NULL, fulfillment_status TEXT NOT NULL DEFAULT 'paid', FOREIGN KEY(order_id) REFERENCES orders(order_id) ON UPDATE NO ACTION ON DELETE CASCADE)")
                database.execSQL("CREATE INDEX IF NOT EXISTS index_order_lines_order_id ON order_lines(order_id)")
                database.execSQL("CREATE INDEX IF NOT EXISTS index_order_lines_sku ON order_lines(sku)")
            }
        }

        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(database: androidx.sqlite.db.SupportSQLiteDatabase) {
                database.execSQL("CREATE TABLE IF NOT EXISTS saved_products (product_id TEXT NOT NULL, saved_at INTEGER NOT NULL, PRIMARY KEY(product_id))")
            }
        }

        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(database: androidx.sqlite.db.SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE orders ADD COLUMN delivery_address_snapshot TEXT NOT NULL DEFAULT ''")
                database.execSQL("ALTER TABLE orders ADD COLUMN delivery_option_snapshot TEXT NOT NULL DEFAULT 'Standard delivery'")
                database.execSQL("ALTER TABLE orders ADD COLUMN delivery_fee_minor INTEGER NOT NULL DEFAULT 0")
                database.execSQL("CREATE TABLE IF NOT EXISTS shopping_addresses (address_id TEXT NOT NULL, label TEXT NOT NULL, recipient TEXT NOT NULL, line1 TEXT NOT NULL, city_region TEXT NOT NULL, postal_code TEXT NOT NULL, delivery_instructions TEXT NOT NULL DEFAULT '', is_selected INTEGER NOT NULL DEFAULT 0, is_validated INTEGER NOT NULL DEFAULT 1, updated_at INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(address_id))")
                database.execSQL("CREATE TABLE IF NOT EXISTS delivery_options (option_id TEXT NOT NULL, label TEXT NOT NULL, description TEXT NOT NULL, fee_minor INTEGER NOT NULL, eta_days INTEGER NOT NULL, is_selected INTEGER NOT NULL DEFAULT 0, available INTEGER NOT NULL DEFAULT 1, updated_at INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(option_id))")
                database.execSQL("CREATE TABLE IF NOT EXISTS search_preferences (preference_id TEXT NOT NULL, query TEXT NOT NULL DEFAULT '', category TEXT NOT NULL DEFAULT 'All', availability_filter TEXT NOT NULL DEFAULT 'Any', sort_mode TEXT NOT NULL DEFAULT 'Recommended', results_open INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(preference_id))")
                database.execSQL("INSERT OR REPLACE INTO shopping_addresses VALUES ('home', 'Home', 'Jordan Lee', '100 Century Avenue, Pudong', 'Shanghai', '200120', 'Leave with the front desk', 1, 1, 0)")
                database.execSQL("INSERT OR REPLACE INTO shopping_addresses VALUES ('office', 'Office', 'Jordan Lee', '500 Zhangyang Road, Pudong', 'Shanghai', '200120', 'Reception on floor 8', 0, 1, 0)")
                database.execSQL("INSERT OR REPLACE INTO delivery_options VALUES ('standard', 'Standard delivery', 'Best value · consolidated delivery', 0, 4, 1, 1, 0)")
                database.execSQL("INSERT OR REPLACE INTO delivery_options VALUES ('express', 'Express delivery', 'Arrives sooner with priority handling', 899, 2, 0, 1, 0)")
                database.execSQL("INSERT OR REPLACE INTO search_preferences VALUES ('current', '', 'All', 'Any', 'Recommended', 0, 0)")
            }
        }

        private val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(database: androidx.sqlite.db.SupportSQLiteDatabase) {
                database.execSQL("CREATE TABLE IF NOT EXISTS product_reviews (review_id TEXT NOT NULL, sku TEXT NOT NULL, rating INTEGER NOT NULL, title TEXT NOT NULL, body TEXT NOT NULL, author_label TEXT NOT NULL, verified_purchase INTEGER NOT NULL, media_type TEXT NOT NULL, created_at INTEGER NOT NULL, helpful_count INTEGER NOT NULL, PRIMARY KEY(review_id))")
                database.execSQL("CREATE INDEX IF NOT EXISTS index_product_reviews_sku ON product_reviews(sku)")
            }
        }

        private val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(database: androidx.sqlite.db.SupportSQLiteDatabase) {
                database.execSQL("CREATE TABLE IF NOT EXISTS support_requests (support_id TEXT NOT NULL, order_id TEXT NOT NULL, topic TEXT NOT NULL, message TEXT NOT NULL, status TEXT NOT NULL, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL, PRIMARY KEY(support_id))")
                database.execSQL("CREATE INDEX IF NOT EXISTS index_support_requests_order_id ON support_requests(order_id)")
            }
        }

        private val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(database: androidx.sqlite.db.SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE orders ADD COLUMN checkout_id TEXT NOT NULL DEFAULT ''")
                database.execSQL("ALTER TABLE orders ADD COLUMN payment_id TEXT NOT NULL DEFAULT ''")
                database.execSQL("ALTER TABLE orders ADD COLUMN payment_receipt_id TEXT NOT NULL DEFAULT ''")
                database.execSQL("ALTER TABLE orders ADD COLUMN payment_result_version INTEGER NOT NULL DEFAULT 0")
                database.execSQL("ALTER TABLE orders ADD COLUMN payment_result_idempotency_key TEXT NOT NULL DEFAULT ''")
                database.execSQL("ALTER TABLE orders ADD COLUMN settled_amount_minor INTEGER NOT NULL DEFAULT 0")
            }
        }
    }
}
