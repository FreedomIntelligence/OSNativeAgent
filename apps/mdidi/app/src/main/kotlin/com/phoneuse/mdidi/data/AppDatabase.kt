package com.phoneuse.mdidi.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject

class AppDatabase(context: Context, databaseName: String = DB_NAME) : SQLiteOpenHelper(context, databaseName, null, DB_VERSION) {

    companion object {
        const val DB_NAME = "didi.db"
        // v2 persisted the PhoneWorld seed. v3/v4 made live rides
        // controller-owned. v5 adds coordinates to the product location
        // catalog. v6 keeps the human-readable endpoints in the durable
        // quote so every execution surface commits the exact same record.
        const val DB_VERSION = 7
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS user_orders (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                service_type TEXT NOT NULL,
                vehicle_type TEXT NOT NULL,
                from_name TEXT NOT NULL,
                from_address TEXT NOT NULL,
                to_name TEXT NOT NULL,
                to_address TEXT NOT NULL,
                price REAL NOT NULL,
                trace_id TEXT NOT NULL DEFAULT '',
                service_kind TEXT NOT NULL DEFAULT 'immediate',
                scheduled_at INTEGER,
                time_zone TEXT NOT NULL DEFAULT 'Asia/Shanghai',
                airport_terminal TEXT NOT NULL DEFAULT '',
                request_signature TEXT NOT NULL DEFAULT '',
                distance_km REAL NOT NULL DEFAULT 0,
                duration_minutes INTEGER NOT NULL DEFAULT 0,
                driver_name TEXT,
                car_number TEXT,
                status TEXT NOT NULL DEFAULT '已叫车',
                driver_lat REAL,
                driver_lng REAL,
                route_progress INTEGER NOT NULL DEFAULT 0,
                eta_minutes INTEGER,
                resource_version INTEGER NOT NULL DEFAULT 1,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL
            )
        """)
        db.execSQL("""CREATE TABLE IF NOT EXISTS ride_operations (
            request_id TEXT PRIMARY KEY, request_signature TEXT NOT NULL, order_id INTEGER NOT NULL
        )""")
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS user_favorites (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                location_id INTEGER NOT NULL,
                location_name TEXT NOT NULL,
                location_address TEXT NOT NULL,
                created_at TEXT NOT NULL
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS user_addresses (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                tag TEXT NOT NULL,
                name TEXT NOT NULL,
                address TEXT NOT NULL,
                is_default INTEGER NOT NULL DEFAULT 0,
                created_at TEXT NOT NULL
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS user_ratings (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                order_id INTEGER NOT NULL,
                driver_name TEXT NOT NULL,
                rating INTEGER NOT NULL,
                content TEXT,
                created_at TEXT NOT NULL
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS user_settings (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                setting_key TEXT NOT NULL,
                setting_value TEXT NOT NULL,
                created_at TEXT NOT NULL
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS event_log (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                event_type TEXT NOT NULL,
                target_type TEXT,
                target_id INTEGER,
                event_id TEXT,
                result TEXT,
                payload TEXT,
                created_at TEXT NOT NULL
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS world_event_ledger (
                event_id TEXT PRIMARY KEY,
                event_type TEXT NOT NULL,
                target_id INTEGER NOT NULL,
                payload TEXT NOT NULL,
                outcome TEXT NOT NULL,
                reason TEXT,
                created_at TEXT NOT NULL
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS ride_estimates (
                trace_id TEXT PRIMARY KEY,
                from_name TEXT NOT NULL,
                from_address TEXT NOT NULL,
                from_lat REAL NOT NULL,
                from_lng REAL NOT NULL,
                to_name TEXT NOT NULL,
                to_address TEXT NOT NULL,
                to_lat REAL NOT NULL,
                to_lng REAL NOT NULL,
                distance_km REAL NOT NULL,
                duration_minutes INTEGER NOT NULL,
                method TEXT NOT NULL,
                offers_json TEXT NOT NULL,
                created_at TEXT NOT NULL
            )
        """)
        createSeedTables(db)
    }

    // -- Baseline seed tables (added by DMW C2 adaptation, see ADAPTATION.md) --
    private fun createSeedTables(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS seed_services (
                id INTEGER PRIMARY KEY,
                name TEXT NOT NULL,
                icon TEXT NOT NULL DEFAULT '',
                route TEXT NOT NULL DEFAULT ''
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS seed_vehicle_types (
                id INTEGER PRIMARY KEY,
                name TEXT NOT NULL,
                category TEXT NOT NULL DEFAULT '',
                base_price REAL NOT NULL DEFAULT 0,
                price_per_km REAL NOT NULL DEFAULT 0,
                wait_time TEXT NOT NULL DEFAULT '',
                description TEXT NOT NULL DEFAULT ''
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS seed_locations (
                id INTEGER PRIMARY KEY,
                name TEXT NOT NULL,
                address TEXT NOT NULL DEFAULT '',
                city TEXT NOT NULL DEFAULT '',
                distance TEXT NOT NULL DEFAULT '',
                category TEXT NOT NULL DEFAULT '',
                latitude REAL,
                longitude REAL
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS seed_orders (
                id INTEGER PRIMARY KEY,
                service_type TEXT NOT NULL,
                vehicle_type TEXT NOT NULL DEFAULT '',
                from_name TEXT NOT NULL DEFAULT '',
                from_address TEXT NOT NULL DEFAULT '',
                to_name TEXT NOT NULL DEFAULT '',
                to_address TEXT NOT NULL DEFAULT '',
                price REAL NOT NULL DEFAULT 0,
                driver_name TEXT NOT NULL DEFAULT '',
                driver_phone TEXT NOT NULL DEFAULT '',
                car_model TEXT NOT NULL DEFAULT '',
                car_number TEXT NOT NULL DEFAULT '',
                status TEXT NOT NULL DEFAULT '',
                date TEXT NOT NULL DEFAULT '',
                duration TEXT NOT NULL DEFAULT '',
                distance TEXT NOT NULL DEFAULT '',
                rating INTEGER NOT NULL DEFAULT 0,
                trace_id TEXT NOT NULL DEFAULT '',
                distance_km REAL NOT NULL DEFAULT 0,
                duration_minutes INTEGER NOT NULL DEFAULT 0,
                driver_lat REAL,
                driver_lng REAL,
                route_progress INTEGER NOT NULL DEFAULT 0,
                eta_minutes INTEGER,
                resource_version INTEGER NOT NULL DEFAULT 1,
                updated_at TEXT NOT NULL DEFAULT ''
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS seed_coupons (
                id INTEGER PRIMARY KEY,
                title TEXT NOT NULL,
                amount REAL NOT NULL DEFAULT 0,
                min_price REAL NOT NULL DEFAULT 0,
                service_type TEXT NOT NULL DEFAULT '',
                expire_date TEXT NOT NULL DEFAULT '',
                is_used INTEGER NOT NULL DEFAULT 0
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS seed_messages (
                id INTEGER PRIMARY KEY,
                title TEXT NOT NULL DEFAULT '',
                content TEXT NOT NULL DEFAULT '',
                type TEXT NOT NULL DEFAULT '',
                date TEXT NOT NULL DEFAULT '',
                is_read INTEGER NOT NULL DEFAULT 0
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS seed_cities (
                id INTEGER PRIMARY KEY,
                name TEXT NOT NULL,
                is_hot INTEGER NOT NULL DEFAULT 0
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS seed_bus_routes (
                id INTEGER PRIMARY KEY,
                name TEXT NOT NULL,
                from_city TEXT NOT NULL DEFAULT '',
                to_city TEXT NOT NULL DEFAULT '',
                price REAL NOT NULL DEFAULT 0,
                schedule TEXT NOT NULL DEFAULT ''
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS seed_saved_addresses (
                id INTEGER PRIMARY KEY,
                tag TEXT NOT NULL DEFAULT '',
                name TEXT NOT NULL DEFAULT '',
                address TEXT NOT NULL DEFAULT ''
            )
        """)
    }

    private fun dropSeedTables(db: SQLiteDatabase) {
        db.execSQL("DROP TABLE IF EXISTS seed_services")
        db.execSQL("DROP TABLE IF EXISTS seed_vehicle_types")
        db.execSQL("DROP TABLE IF EXISTS seed_locations")
        db.execSQL("DROP TABLE IF EXISTS seed_orders")
        db.execSQL("DROP TABLE IF EXISTS seed_coupons")
        db.execSQL("DROP TABLE IF EXISTS seed_messages")
        db.execSQL("DROP TABLE IF EXISTS seed_cities")
        db.execSQL("DROP TABLE IF EXISTS seed_bus_routes")
        db.execSQL("DROP TABLE IF EXISTS seed_saved_addresses")
    }

    private fun addBookingColumns(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE user_orders ADD COLUMN service_kind TEXT NOT NULL DEFAULT 'immediate'")
        db.execSQL("ALTER TABLE user_orders ADD COLUMN scheduled_at INTEGER")
        db.execSQL("ALTER TABLE user_orders ADD COLUMN time_zone TEXT NOT NULL DEFAULT 'Asia/Shanghai'")
        db.execSQL("ALTER TABLE user_orders ADD COLUMN airport_terminal TEXT NOT NULL DEFAULT ''")
        db.execSQL("ALTER TABLE user_orders ADD COLUMN request_signature TEXT NOT NULL DEFAULT ''")
        db.execSQL("CREATE TABLE IF NOT EXISTS ride_operations (request_id TEXT PRIMARY KEY, request_signature TEXT NOT NULL, order_id INTEGER NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion == 6) { addBookingColumns(db); return }
        if (oldVersion in 4..5 && newVersion >= 6) {
            // v5 introduced coordinate columns, but an already-seeded v5
            // database can still contain only NULL coordinates after an APK
            // asset update. Rebuild deterministic product/world seed tables
            // for both v4 and v5 while preserving every user_* table.
            dropSeedTables(db)
            db.execSQL("ALTER TABLE ride_estimates ADD COLUMN from_address TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE ride_estimates ADD COLUMN to_address TEXT NOT NULL DEFAULT ''")
            db.execSQL(
                "UPDATE ride_estimates SET from_address = from_lng || ',' || from_lat " +
                    "WHERE from_address = ''"
            )
            db.execSQL(
                "UPDATE ride_estimates SET to_address = to_lng || ',' || to_lat " +
                    "WHERE to_address = ''"
            )
            addBookingColumns(db)
            onCreate(db)
            return
        }
        db.execSQL("DROP TABLE IF EXISTS user_orders")
        db.execSQL("DROP TABLE IF EXISTS user_favorites")
        db.execSQL("DROP TABLE IF EXISTS user_addresses")
        db.execSQL("DROP TABLE IF EXISTS user_ratings")
        db.execSQL("DROP TABLE IF EXISTS user_settings")
        db.execSQL("DROP TABLE IF EXISTS event_log")
        db.execSQL("DROP TABLE IF EXISTS world_event_ledger")
        db.execSQL("DROP TABLE IF EXISTS ride_estimates")
        dropSeedTables(db)
        onCreate(db)
    }

    // ===== Baseline seed / reset / inject (added by DMW C2 adaptation, see ADAPTATION.md) =====

    fun isSeeded(): Boolean {
        val db = readableDatabase
        val cursor = db.rawQuery("SELECT COUNT(*) FROM seed_orders", null)
        val seeded = cursor.moveToFirst() && cursor.getInt(0) > 0
        cursor.close()
        return seeded
    }

    /** Wipes every user-generated and baseline table (baseline is re-inserted by caller). */
    fun clearAllData() {
        val db = writableDatabase
        listOf(
            "ride_operations", "user_orders", "user_favorites", "user_addresses", "user_ratings",
            "user_settings", "event_log", "world_event_ledger", "ride_estimates",
            "seed_services", "seed_vehicle_types", "seed_locations", "seed_orders",
            "seed_coupons", "seed_messages", "seed_cities", "seed_bus_routes",
            "seed_saved_addresses"
        ).forEach { db.delete(it, null, null) }
    }

    fun insertBaseline(seed: SeedData) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            seed.services.forEach { s ->
                db.insert("seed_services", null, ContentValues().apply {
                    put("id", s.id); put("name", s.name); put("icon", s.icon); put("route", s.route)
                })
            }
            seed.vehicle_types.forEach { v ->
                db.insert("seed_vehicle_types", null, ContentValues().apply {
                    put("id", v.id); put("name", v.name); put("category", v.category)
                    put("base_price", v.basePrice); put("price_per_km", v.pricePerKm)
                    put("wait_time", v.waitTime); put("description", v.description)
                })
            }
            seed.locations.forEach { l ->
                db.insert("seed_locations", null, ContentValues().apply {
                    put("id", l.id); put("name", l.name); put("address", l.address)
                    put("city", l.city); put("distance", l.distance); put("category", l.category)
                    if (l.latitude != null) put("latitude", l.latitude)
                    if (l.longitude != null) put("longitude", l.longitude)
                })
            }
            seed.orders.forEach { o ->
                db.insert("seed_orders", null, ContentValues().apply {
                    put("id", o.id); put("service_type", o.serviceType); put("vehicle_type", o.vehicleType)
                    put("from_name", o.fromName); put("from_address", o.fromAddress)
                    put("to_name", o.toName); put("to_address", o.toAddress)
                    put("price", o.price); put("driver_name", o.driverName)
                    put("driver_phone", o.driverPhone); put("car_model", o.carModel)
                    put("car_number", o.carNumber); put("status", o.status); put("date", o.date)
                    put("duration", o.duration); put("distance", o.distance); put("rating", o.rating)
                })
            }
            seed.coupons.forEach { c ->
                db.insert("seed_coupons", null, ContentValues().apply {
                    put("id", c.id); put("title", c.title); put("amount", c.amount)
                    put("min_price", c.minPrice); put("service_type", c.serviceType)
                    put("expire_date", c.expireDate); put("is_used", if (c.isUsed) 1 else 0)
                })
            }
            seed.messages.forEach { m ->
                db.insert("seed_messages", null, ContentValues().apply {
                    put("id", m.id); put("title", m.title); put("content", m.content)
                    put("type", m.type); put("date", m.date); put("is_read", if (m.isRead) 1 else 0)
                })
            }
            seed.cities.forEach { c ->
                db.insert("seed_cities", null, ContentValues().apply {
                    put("id", c.id); put("name", c.name); put("is_hot", if (c.isHot) 1 else 0)
                })
            }
            seed.bus_routes.forEach { b ->
                db.insert("seed_bus_routes", null, ContentValues().apply {
                    put("id", b.id); put("name", b.name); put("from_city", b.fromCity)
                    put("to_city", b.toCity); put("price", b.price); put("schedule", b.schedule)
                })
            }
            seed.saved_addresses.forEach { a ->
                db.insert("seed_saved_addresses", null, ContentValues().apply {
                    put("id", a.id); put("tag", a.tag); put("name", a.name); put("address", a.address)
                })
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun readSeedData(): SeedData {
        val db = readableDatabase
        val services = mutableListOf<ServiceItem>()
        db.rawQuery("SELECT id, name, icon, route FROM seed_services ORDER BY id", null).use { c ->
            while (c.moveToNext()) services.add(ServiceItem(c.getInt(0), c.getString(1), c.getString(2), c.getString(3)))
        }
        val vehicleTypes = mutableListOf<VehicleType>()
        db.rawQuery("SELECT id, name, category, base_price, price_per_km, wait_time, description FROM seed_vehicle_types ORDER BY id", null).use { c ->
            while (c.moveToNext()) vehicleTypes.add(VehicleType(c.getInt(0), c.getString(1), c.getString(2), c.getDouble(3), c.getDouble(4), c.getString(5), c.getString(6)))
        }
        val locations = mutableListOf<Location>()
        db.rawQuery("SELECT id, name, address, city, distance, category, latitude, longitude FROM seed_locations ORDER BY id", null).use { c ->
            while (c.moveToNext()) locations.add(Location(
                c.getInt(0), c.getString(1), c.getString(2), c.getString(3),
                c.getString(4), c.getString(5),
                if (c.isNull(6)) null else c.getDouble(6),
                if (c.isNull(7)) null else c.getDouble(7),
            ))
        }
        val orders = mutableListOf<Order>()
        db.rawQuery("SELECT id, service_type, vehicle_type, from_name, from_address, to_name, to_address, price, driver_name, driver_phone, car_model, car_number, status, date, duration, distance, rating FROM seed_orders ORDER BY id", null).use { c ->
            while (c.moveToNext()) orders.add(Order(
                c.getInt(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4),
                c.getString(5), c.getString(6), c.getDouble(7), c.getString(8), c.getString(9),
                c.getString(10), c.getString(11), c.getString(12), c.getString(13),
                c.getString(14), c.getString(15), c.getInt(16)))
        }
        val coupons = mutableListOf<Coupon>()
        db.rawQuery("SELECT id, title, amount, min_price, service_type, expire_date, is_used FROM seed_coupons ORDER BY id", null).use { c ->
            while (c.moveToNext()) coupons.add(Coupon(c.getInt(0), c.getString(1), c.getDouble(2), c.getDouble(3), c.getString(4), c.getString(5), c.getInt(6) != 0))
        }
        val messages = mutableListOf<Message>()
        db.rawQuery("SELECT id, title, content, type, date, is_read FROM seed_messages ORDER BY id", null).use { c ->
            while (c.moveToNext()) messages.add(Message(c.getInt(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4), c.getInt(5) != 0))
        }
        val cities = mutableListOf<City>()
        db.rawQuery("SELECT id, name, is_hot FROM seed_cities ORDER BY id", null).use { c ->
            while (c.moveToNext()) cities.add(City(c.getInt(0), c.getString(1), c.getInt(2) != 0))
        }
        val busRoutes = mutableListOf<BusRoute>()
        db.rawQuery("SELECT id, name, from_city, to_city, price, schedule FROM seed_bus_routes ORDER BY id", null).use { c ->
            while (c.moveToNext()) busRoutes.add(BusRoute(c.getInt(0), c.getString(1), c.getString(2), c.getString(3), c.getDouble(4), c.getString(5)))
        }
        val savedAddresses = mutableListOf<SavedAddress>()
        db.rawQuery("SELECT id, tag, name, address FROM seed_saved_addresses ORDER BY id", null).use { c ->
            while (c.moveToNext()) savedAddresses.add(SavedAddress(c.getInt(0), c.getString(1), c.getString(2), c.getString(3)))
        }
        return SeedData(services, vehicleTypes, locations, orders, coupons, messages, cities, busRoutes, savedAddresses)
    }

    data class RideOrderState(
        val id: Int,
        val table: String,
        val serviceType: String,
        val vehicleType: String,
        val fromName: String,
        val fromAddress: String,
        val toName: String,
        val toAddress: String,
        val price: Double,
        val traceId: String,
        val distanceKm: Double,
        val durationMinutes: Int,
        val driverName: String?,
        val carNumber: String?,
        val status: String,
        val driverLat: Double?,
        val driverLng: Double?,
        val routeProgress: Int,
        val etaMinutes: Int?,
        val resourceVersion: Int,
        val createdAt: String,
        val updatedAt: String,
        val booking: RideBooking = RideBooking(),
    )

    data class WorldEventApplyResult(
        val outcome: String,
        val reason: String? = null,
        val order: RideOrderState? = null
    )

    private data class LedgerEntry(
        val eventType: String,
        val targetId: Int,
        val payload: String
    )

    fun getRideOrder(orderId: Int): RideOrderState? {
        val db = readableDatabase
        return readRideOrder(db, "user_orders", orderId)
            ?: readRideOrder(db, "seed_orders", orderId)
    }

    private fun readRideOrder(db: SQLiteDatabase, table: String, orderId: Int): RideOrderState? {
        val createdColumn = if (table == "user_orders") "created_at" else "date"
        val bookingColumns = if (table == "user_orders") "service_kind,scheduled_at,time_zone,airport_terminal" else "'immediate',NULL,'Asia/Shanghai',''"
        val sql = """
            SELECT id, service_type, vehicle_type, from_name, from_address, to_name, to_address,
                   price, trace_id, distance_km, duration_minutes, driver_name, car_number, status,
                   driver_lat, driver_lng, route_progress, eta_minutes, resource_version,
                   $createdColumn, updated_at, $bookingColumns
              FROM $table WHERE id=? LIMIT 1
        """.trimIndent()
        return db.rawQuery(sql, arrayOf(orderId.toString())).use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            RideOrderState(
                id = cursor.getInt(0),
                table = table,
                serviceType = cursor.getString(1),
                vehicleType = cursor.getString(2),
                fromName = cursor.getString(3),
                fromAddress = cursor.getString(4),
                toName = cursor.getString(5),
                toAddress = cursor.getString(6),
                price = cursor.getDouble(7),
                traceId = cursor.getString(8),
                distanceKm = cursor.getDouble(9),
                durationMinutes = cursor.getInt(10),
                driverName = cursor.getString(11),
                carNumber = cursor.getString(12),
                status = cursor.getString(13),
                driverLat = if (cursor.isNull(14)) null else cursor.getDouble(14),
                driverLng = if (cursor.isNull(15)) null else cursor.getDouble(15),
                routeProgress = cursor.getInt(16),
                etaMinutes = if (cursor.isNull(17)) null else cursor.getInt(17),
                resourceVersion = cursor.getInt(18),
                createdAt = cursor.getString(19),
                updatedAt = cursor.getString(20),
                booking = RideBooking(cursor.getString(21), if (cursor.isNull(22)) null else cursor.getLong(22), cursor.getString(23), cursor.getString(24))
            )
        }
    }

    fun applyOrderStatusEvent(
        eventId: String,
        orderId: Int,
        requestedStatus: String,
        driverName: String?,
        carNumber: String?,
        logicalTs: Long,
        payload: String
    ): WorldEventApplyResult {
        val db = writableDatabase
        db.beginTransaction()
        try {
            replayResult(db, eventId, "order_status", orderId, payload)?.let { replay ->
                writeWorldAttempt(db, "inject_order_status", eventId, orderId, payload, replay.outcome, replay.reason, logicalTs)
                db.setTransactionSuccessful()
                return replay
            }

            val status = RideStatePolicy.normalize(requestedStatus)
                ?: return rejectNewEvent(db, eventId, "order_status", orderId, payload, "invalid_status", logicalTs, "inject_order_status")
                    .also { db.setTransactionSuccessful() }
            val current = readRideOrder(db, "user_orders", orderId)
                ?: readRideOrder(db, "seed_orders", orderId)
                ?: return rejectNewEvent(db, eventId, "order_status", orderId, payload, "order_not_found", logicalTs, "inject_order_status")
                    .also { db.setTransactionSuccessful() }
            if (status in setOf(RideStatePolicy.ARRIVED, RideStatePolicy.IN_TRIP, RideStatePolicy.COMPLETED) &&
                current.booking.scheduledAt?.let { logicalTs < it } == true) {
                return rejectNewEvent(db, eventId, "order_status", orderId, payload, "scheduled_time_not_reached", logicalTs, "inject_order_status")
                    .also { db.setTransactionSuccessful() }
            }
            if (!RideStatePolicy.canTransition(current.status, status)) {
                return rejectNewEvent(db, eventId, "order_status", orderId, payload, "invalid_transition:${current.status}->$status", logicalTs, "inject_order_status")
                    .also { db.setTransactionSuccessful() }
            }

            val cleanDriver = driverName?.trim()?.takeIf { it.isNotEmpty() }
            val cleanCar = carNumber?.trim()?.takeIf { it.isNotEmpty() }
            if (status == RideStatePolicy.ACCEPTED &&
                (cleanDriver ?: current.driverName).isNullOrBlank()
            ) {
                return rejectNewEvent(db, eventId, "order_status", orderId, payload, "missing_driver_name", logicalTs, "inject_order_status")
                    .also { db.setTransactionSuccessful() }
            }
            if (status == RideStatePolicy.ACCEPTED &&
                (cleanCar ?: current.carNumber).isNullOrBlank()
            ) {
                return rejectNewEvent(db, eventId, "order_status", orderId, payload, "missing_car_number", logicalTs, "inject_order_status")
                    .also { db.setTransactionSuccessful() }
            }

            val values = ContentValues().apply {
                put("status", status)
                cleanDriver?.let { put("driver_name", it) }
                cleanCar?.let { put("car_number", it) }
                if (status == RideStatePolicy.ARRIVED || status == RideStatePolicy.COMPLETED) {
                    put("route_progress", 100)
                    put("eta_minutes", 0)
                }
                put("resource_version", current.resourceVersion + 1)
                put("updated_at", logicalTs.toString())
            }
            db.update(current.table, values, "id=?", arrayOf(orderId.toString()))
            recordNewEvent(db, eventId, "order_status", orderId, payload, "accepted", null, logicalTs, "inject_order_status")
            val updated = readRideOrder(db, current.table, orderId)
            db.setTransactionSuccessful()
            return WorldEventApplyResult("accepted", order = updated)
        } finally {
            db.endTransaction()
        }
    }

    fun applyDriverLocationEvent(
        eventId: String,
        orderId: Int,
        latitude: Double,
        longitude: Double,
        routeProgress: Int,
        etaMinutes: Int,
        logicalTs: Long,
        payload: String
    ): WorldEventApplyResult {
        val db = writableDatabase
        db.beginTransaction()
        try {
            replayResult(db, eventId, "driver_location", orderId, payload)?.let { replay ->
                writeWorldAttempt(db, "inject_driver_location", eventId, orderId, payload, replay.outcome, replay.reason, logicalTs)
                db.setTransactionSuccessful()
                return replay
            }
            val current = readRideOrder(db, "user_orders", orderId)
                ?: readRideOrder(db, "seed_orders", orderId)
                ?: return rejectNewEvent(db, eventId, "driver_location", orderId, payload, "order_not_found", logicalTs, "inject_driver_location")
                    .also { db.setTransactionSuccessful() }
            val invalidReason = when {
                !RideStatePolicy.acceptsDriverLocation(current.status) -> "location_not_allowed_for_status:${current.status}"
                latitude !in -90.0..90.0 -> "invalid_latitude"
                longitude !in -180.0..180.0 -> "invalid_longitude"
                routeProgress !in 0..100 -> "invalid_route_progress"
                etaMinutes !in 0..240 -> "invalid_eta_minutes"
                else -> null
            }
            if (invalidReason != null) {
                return rejectNewEvent(db, eventId, "driver_location", orderId, payload, invalidReason, logicalTs, "inject_driver_location")
                    .also { db.setTransactionSuccessful() }
            }

            val values = ContentValues().apply {
                put("driver_lat", latitude)
                put("driver_lng", longitude)
                put("route_progress", routeProgress)
                put("eta_minutes", etaMinutes)
                put("resource_version", current.resourceVersion + 1)
                put("updated_at", logicalTs.toString())
            }
            db.update(current.table, values, "id=?", arrayOf(orderId.toString()))
            recordNewEvent(db, eventId, "driver_location", orderId, payload, "accepted", null, logicalTs, "inject_driver_location")
            val updated = readRideOrder(db, current.table, orderId)
            db.setTransactionSuccessful()
            return WorldEventApplyResult("accepted", order = updated)
        } finally {
            db.endTransaction()
        }
    }

    private fun replayResult(
        db: SQLiteDatabase,
        eventId: String,
        eventType: String,
        targetId: Int,
        payload: String
    ): WorldEventApplyResult? {
        val existing = db.rawQuery(
            "SELECT event_type, target_id, payload FROM world_event_ledger WHERE event_id=?",
            arrayOf(eventId)
        ).use { cursor ->
            if (cursor.moveToFirst()) LedgerEntry(cursor.getString(0), cursor.getInt(1), cursor.getString(2)) else null
        } ?: return null
        val order = readRideOrder(db, "user_orders", targetId)
            ?: readRideOrder(db, "seed_orders", targetId)
        return if (existing.eventType == eventType && existing.targetId == targetId && existing.payload == payload) {
            WorldEventApplyResult("duplicate", "event_replayed", order)
        } else {
            WorldEventApplyResult("rejected", "event_id_payload_mismatch", order)
        }
    }

    private fun rejectNewEvent(
        db: SQLiteDatabase,
        eventId: String,
        eventType: String,
        targetId: Int,
        payload: String,
        reason: String,
        logicalTs: Long,
        logType: String
    ): WorldEventApplyResult {
        recordNewEvent(db, eventId, eventType, targetId, payload, "rejected", reason, logicalTs, logType)
        val order = readRideOrder(db, "user_orders", targetId)
            ?: readRideOrder(db, "seed_orders", targetId)
        return WorldEventApplyResult("rejected", reason, order)
    }

    private fun recordNewEvent(
        db: SQLiteDatabase,
        eventId: String,
        eventType: String,
        targetId: Int,
        payload: String,
        outcome: String,
        reason: String?,
        logicalTs: Long,
        logType: String
    ) {
        db.insertOrThrow("world_event_ledger", null, ContentValues().apply {
            put("event_id", eventId)
            put("event_type", eventType)
            put("target_id", targetId)
            put("payload", payload)
            put("outcome", outcome)
            put("reason", reason)
            put("created_at", logicalTs.toString())
        })
        writeWorldAttempt(db, logType, eventId, targetId, payload, outcome, reason, logicalTs)
    }

    private fun writeWorldAttempt(
        db: SQLiteDatabase,
        eventType: String,
        eventId: String,
        targetId: Int,
        payload: String,
        result: String,
        reason: String?,
        logicalTs: Long
    ) {
        val resultPayload = try {
            JSONObject(payload)
        } catch (_: Exception) {
            JSONObject().put("input", payload)
        }.put("result", result).apply {
            if (reason != null) put("reason", reason)
        }.toString()
        db.insert("event_log", null, ContentValues().apply {
            put("event_type", eventType)
            put("target_type", "order")
            put("target_id", targetId)
            put("event_id", eventId)
            put("result", result)
            put("payload", resultPayload)
            put("created_at", logicalTs.toString())
        })
    }

    // ── User Orders ───────────────────────────────────────

    data class UserOrder(
        val id: Long, val serviceType: String, val vehicleType: String,
        val fromName: String, val fromAddress: String,
        val toName: String, val toAddress: String,
        val price: Double, val driverName: String?, val carNumber: String?,
        val status: String, val driverLat: Double?, val driverLng: Double?,
        val routeProgress: Int, val etaMinutes: Int?, val resourceVersion: Int,
        val createdAt: String, val updatedAt: String, val booking: RideBooking = RideBooking()
    )

    data class RideEstimateRecord(
        val traceId: String,
        val fromName: String,
        val fromAddress: String,
        val fromLat: Double,
        val fromLng: Double,
        val toName: String,
        val toAddress: String,
        val toLat: Double,
        val toLng: Double,
        val distanceKm: Double,
        val durationMinutes: Int,
        val method: String,
        val offersJson: String,
        val createdAt: String,
    )

    fun saveRideEstimate(
        traceId: String,
        fromName: String,
        fromAddress: String,
        from: RidePoint,
        toName: String,
        toAddress: String,
        to: RidePoint,
        route: RideRouteQuote,
        products: List<RideProductQuote>,
    ) {
        val offers = JSONArray().apply {
            products.forEach { product ->
                put(JSONObject()
                    .put("productName", product.productName)
                    .put("productCategory", product.productCategory)
                    .put("priceText", product.priceText)
                    .put("price", product.price))
            }
        }
        writableDatabase.insertWithOnConflict(
            "ride_estimates",
            null,
            ContentValues().apply {
                put("trace_id", traceId)
                put("from_name", fromName)
                put("from_address", fromAddress)
                put("from_lat", from.latitude)
                put("from_lng", from.longitude)
                put("to_name", toName)
                put("to_address", toAddress)
                put("to_lat", to.latitude)
                put("to_lng", to.longitude)
                put("distance_km", route.distanceKm)
                put("duration_minutes", route.durationMinutes)
                put("method", route.method)
                put("offers_json", offers.toString())
                put("created_at", System.currentTimeMillis().toString())
            },
            SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    fun getRideEstimate(traceId: String): RideEstimateRecord? = readableDatabase.rawQuery(
        """SELECT trace_id, from_name, from_address, from_lat, from_lng,
                  to_name, to_address, to_lat, to_lng,
                  distance_km, duration_minutes, method, offers_json, created_at
             FROM ride_estimates WHERE trace_id=? LIMIT 1""",
        arrayOf(traceId),
    ).use { cursor ->
        if (!cursor.moveToFirst()) return@use null
        RideEstimateRecord(
            traceId = cursor.getString(0),
            fromName = cursor.getString(1),
            fromAddress = cursor.getString(2),
            fromLat = cursor.getDouble(3),
            fromLng = cursor.getDouble(4),
            toName = cursor.getString(5),
            toAddress = cursor.getString(6),
            toLat = cursor.getDouble(7),
            toLng = cursor.getDouble(8),
            distanceKm = cursor.getDouble(9),
            durationMinutes = cursor.getInt(10),
            method = cursor.getString(11),
            offersJson = cursor.getString(12),
            createdAt = cursor.getString(13),
        )
    }

    fun findActiveUserOrderIdByTraceId(traceId: String): Long? {
        if (traceId.isBlank()) return null
        return readableDatabase.rawQuery(
            "SELECT id FROM user_orders WHERE trace_id=? AND status NOT IN (?,?) " +
                "ORDER BY id DESC LIMIT 1",
            arrayOf(traceId, RideStatePolicy.COMPLETED, RideStatePolicy.CANCELLED),
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else null }
    }

    fun callRide(serviceType: String, vehicleType: String, fromName: String, fromAddress: String,
                 toName: String, toAddress: String, price: Double, traceId: String,
                 distanceKm: Double, durationMinutes: Int, booking: RideBooking = RideBooking(),
                 requestId: String = "", requestSignature: String = ""): Long {
        require(serviceType.isNotBlank()) { "service_type is required" }
        require(vehicleType.isNotBlank()) { "vehicle_type is required" }
        require(fromName.isNotBlank() && fromAddress.isNotBlank()) { "pickup is incomplete" }
        require(toName.isNotBlank() && toAddress.isNotBlank()) { "destination is incomplete" }
        require(price.isFinite() && price > 0.0) { "price must be positive" }
        require(traceId.isNotBlank()) { "trace_id is required" }
        require(distanceKm.isFinite() && distanceKm > 0.0) { "distance_km must be positive" }
        require(durationMinutes > 0) { "duration_minutes must be positive" }
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (requestId.isNotBlank()) db.rawQuery(
                "SELECT request_signature,order_id FROM ride_operations WHERE request_id=?", arrayOf(requestId)).use { c ->
                if (c.moveToFirst()) {
                    require(c.getString(0) == requestSignature) { "request_id conflicts with previous order arguments" }
                    db.setTransactionSuccessful()
                    return c.getLong(1)
                }
            }
            if (requestId.isBlank()) db.rawQuery("SELECT id,request_signature,vehicle_type FROM user_orders WHERE trace_id=? AND status NOT IN (?,?) ORDER BY id DESC",
                arrayOf(traceId, RideStatePolicy.COMPLETED, RideStatePolicy.CANCELLED)).use { c ->
                while (c.moveToNext()) if (c.getString(1) == requestSignature ||
                    (c.getString(1).isEmpty() && booking.kind == "immediate" && c.getString(2) == vehicleType)) {
                    val existing = c.getLong(0)
                    db.setTransactionSuccessful()
                    return existing
                }
            }
            booking.validate(System.currentTimeMillis())
            val now = System.currentTimeMillis().toString()
            val orderId = db.rawQuery(
                "SELECT COALESCE(MAX(id), 10000) + 1 FROM user_orders WHERE id >= 10001",
                null
            ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else 10001L }
            val values = ContentValues().apply {
                put("id", orderId)
                put("service_type", serviceType)
                put("vehicle_type", vehicleType)
                put("from_name", fromName)
                put("from_address", fromAddress)
                put("to_name", toName)
                put("to_address", toAddress)
                put("price", price)
                put("trace_id", traceId)
                put("service_kind", booking.kind)
                if (booking.scheduledAt != null) put("scheduled_at", booking.scheduledAt)
                put("time_zone", booking.timeZone)
                put("airport_terminal", booking.airportTerminal)
                put("request_signature", requestSignature)
                put("distance_km", distanceKm)
                put("duration_minutes", durationMinutes)
                put("status", if (booking.scheduledAt != null) RideStatePolicy.SCHEDULED else RideStatePolicy.CALLED)
                put("created_at", now)
                put("updated_at", now)
            }
            db.insertOrThrow("user_orders", null, values)
            logEvent("call_ride", "order", orderId.toInt(),
                "$vehicleType: $fromName -> $toName, $price 元")
            logEvent("taxi_create_order", "order", orderId.toInt(), requestSignature, result = "created")
            if (requestId.isNotBlank()) db.insertOrThrow("ride_operations", null, ContentValues().apply {
                put("request_id", requestId); put("request_signature", requestSignature); put("order_id", orderId)
            })
            db.setTransactionSuccessful()
            return orderId
        } finally { db.endTransaction() }
    }

    fun getUserOrders(): List<UserOrder> {
        val db = readableDatabase
        val cursor = db.rawQuery(
            "SELECT id, service_type, vehicle_type, from_name, from_address, to_name, to_address, price, driver_name, car_number, status, driver_lat, driver_lng, route_progress, eta_minutes, resource_version, created_at, updated_at, service_kind, scheduled_at, time_zone, airport_terminal FROM user_orders ORDER BY id DESC",
            null
        )
        val list = mutableListOf<UserOrder>()
        while (cursor.moveToNext()) {
            list.add(UserOrder(
                cursor.getLong(0), cursor.getString(1), cursor.getString(2),
                cursor.getString(3), cursor.getString(4),
                cursor.getString(5), cursor.getString(6),
                cursor.getDouble(7), cursor.getString(8), cursor.getString(9), cursor.getString(10),
                if (cursor.isNull(11)) null else cursor.getDouble(11),
                if (cursor.isNull(12)) null else cursor.getDouble(12), cursor.getInt(13),
                if (cursor.isNull(14)) null else cursor.getInt(14), cursor.getInt(15),
                cursor.getString(16), cursor.getString(17),
                RideBooking(cursor.getString(18), if (cursor.isNull(19)) null else cursor.getLong(19), cursor.getString(20), cursor.getString(21))
            ))
        }
        cursor.close()
        return list
    }

    fun getCurrentOpenRideOrder(): RideOrderState? {
        val db = readableDatabase
        fun newestId(table: String): Int? = db.rawQuery(
            "SELECT id FROM $table WHERE status NOT IN (?, ?) ORDER BY id DESC LIMIT 1",
            arrayOf(RideStatePolicy.COMPLETED, RideStatePolicy.CANCELLED),
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getInt(0) else null }
        val userId = newestId("user_orders")
        if (userId != null) return readRideOrder(db, "user_orders", userId)
        val seedId = newestId("seed_orders") ?: return null
        return readRideOrder(db, "seed_orders", seedId)
    }

    fun cancelRideOrder(orderId: Int, reason: String): RideOrderState {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val current = readRideOrder(db, "user_orders", orderId)
                ?: readRideOrder(db, "seed_orders", orderId)
                ?: throw IllegalArgumentException("order_id not found")
            require(RideStatePolicy.canTransition(current.status, RideStatePolicy.CANCELLED)) {
                "order cannot be cancelled from ${current.status}"
            }
            val now = System.currentTimeMillis()
            db.update(
                current.table,
                ContentValues().apply {
                    put("status", RideStatePolicy.CANCELLED)
                    put("resource_version", current.resourceVersion + 1)
                    put("updated_at", now.toString())
                },
                "id=?",
                arrayOf(orderId.toString()),
            )
            db.insert("event_log", null, ContentValues().apply {
                put("event_type", "cancel_ride")
                put("target_type", "order")
                put("target_id", orderId)
                put("payload", JSONObject().put("reason", reason).toString())
                put("result", "accepted")
                put("created_at", now.toString())
            })
            val updated = requireNotNull(readRideOrder(db, current.table, orderId))
            db.setTransactionSuccessful()
            return updated
        } finally {
            db.endTransaction()
        }
    }

    // ── User Favorites ────────────────────────────────────

    data class FavoriteLocation(val id: Long, val locationId: Int, val locationName: String, val locationAddress: String, val createdAt: String)

    fun addFavorite(locationId: Int, locationName: String, locationAddress: String) {
        val db = writableDatabase
        val values = ContentValues().apply {
            put("location_id", locationId)
            put("location_name", locationName)
            put("location_address", locationAddress)
            put("created_at", System.currentTimeMillis().toString())
        }
        db.insert("user_favorites", null, values)
        logEvent("add_favorite", "location", locationId, locationName)
    }

    fun removeFavorite(locationId: Int) {
        writableDatabase.delete("user_favorites", "location_id=?", arrayOf(locationId.toString()))
    }

    fun isFavorite(locationId: Int): Boolean {
        val db = readableDatabase
        val cursor = db.rawQuery("SELECT COUNT(*) FROM user_favorites WHERE location_id=?", arrayOf(locationId.toString()))
        val isFav = if (cursor.moveToFirst()) cursor.getInt(0) > 0 else false
        cursor.close()
        return isFav
    }

    fun getFavorites(): List<FavoriteLocation> {
        val db = readableDatabase
        val cursor = db.rawQuery("SELECT id, location_id, location_name, location_address, created_at FROM user_favorites ORDER BY id DESC", null)
        val list = mutableListOf<FavoriteLocation>()
        while (cursor.moveToNext()) {
            list.add(FavoriteLocation(cursor.getLong(0), cursor.getInt(1), cursor.getString(2), cursor.getString(3), cursor.getString(4)))
        }
        cursor.close()
        return list
    }

    // ── Seed Data Import ─────────────────────────────────

    fun initSeedAddresses(seedAddresses: List<com.phoneuse.mdidi.data.SavedAddress>) {
        val db = readableDatabase
        val cursor = db.rawQuery("SELECT COUNT(*) FROM user_addresses", null)
        val count = if (cursor.moveToFirst()) cursor.getInt(0) else 0
        cursor.close()
        if (count == 0) {
            seedAddresses.forEach { addr ->
                addAddress(addr.tag, addr.name, addr.address, addr.tag == "家")
            }
        }
    }

    // ── User Addresses ────────────────────────────────────

    data class UserAddress(val id: Long, val tag: String, val name: String, val address: String, val isDefault: Boolean, val createdAt: String)

    fun addAddress(tag: String, name: String, address: String, isDefault: Boolean = false): Long {
        val db = writableDatabase
        if (isDefault) {
            val cv = ContentValues().apply { put("is_default", 0) }
            db.update("user_addresses", cv, null, null)
        }
        val values = ContentValues().apply {
            put("tag", tag)
            put("name", name)
            put("address", address)
            put("is_default", if (isDefault) 1 else 0)
            put("created_at", System.currentTimeMillis().toString())
        }
        val id = db.insert("user_addresses", null, values)
        logEvent("add_address", "address", id.toInt(), "$tag: $name")
        return id
    }

    fun updateAddress(id: Long, tag: String, name: String, address: String, isDefault: Boolean) {
        val db = writableDatabase
        if (isDefault) {
            val cv = ContentValues().apply { put("is_default", 0) }
            db.update("user_addresses", cv, null, null)
        }
        val values = ContentValues().apply {
            put("tag", tag)
            put("name", name)
            put("address", address)
            put("is_default", if (isDefault) 1 else 0)
        }
        db.update("user_addresses", values, "id=?", arrayOf(id.toString()))
    }

    fun deleteAddress(id: Long) {
        writableDatabase.delete("user_addresses", "id=?", arrayOf(id.toString()))
    }

    fun getUserAddresses(): List<UserAddress> {
        val db = readableDatabase
        val cursor = db.rawQuery("SELECT id, tag, name, address, is_default, created_at FROM user_addresses ORDER BY is_default DESC, id DESC", null)
        val list = mutableListOf<UserAddress>()
        while (cursor.moveToNext()) {
            list.add(UserAddress(cursor.getLong(0), cursor.getString(1), cursor.getString(2), cursor.getString(3), cursor.getInt(4) == 1, cursor.getString(5)))
        }
        cursor.close()
        return list
    }

    // ── User Ratings ──────────────────────────────────────

    data class UserRating(val id: Long, val orderId: Int, val driverName: String, val rating: Int, val content: String?, val createdAt: String)

    fun addRating(orderId: Int, driverName: String, rating: Int, content: String? = null) {
        val db = writableDatabase
        val values = ContentValues().apply {
            put("order_id", orderId)
            put("driver_name", driverName)
            put("rating", rating)
            put("content", content)
            put("created_at", System.currentTimeMillis().toString())
        }
        db.insert("user_ratings", null, values)
        logEvent("rate_driver", "order", orderId, "rating=$rating driver=$driverName")
    }

    fun getRating(orderId: Int): UserRating? {
        val db = readableDatabase
        val cursor = db.rawQuery("SELECT id, order_id, driver_name, rating, content, created_at FROM user_ratings WHERE order_id=? LIMIT 1", arrayOf(orderId.toString()))
        val r = if (cursor.moveToFirst()) UserRating(cursor.getLong(0), cursor.getInt(1), cursor.getString(2), cursor.getInt(3), cursor.getString(4), cursor.getString(5)) else null
        cursor.close()
        return r
    }

    fun getAllRatings(): List<UserRating> {
        val db = readableDatabase
        val cursor = db.rawQuery("SELECT id, order_id, driver_name, rating, content, created_at FROM user_ratings ORDER BY id DESC", null)
        val list = mutableListOf<UserRating>()
        while (cursor.moveToNext()) {
            list.add(UserRating(cursor.getLong(0), cursor.getInt(1), cursor.getString(2), cursor.getInt(3), cursor.getString(4), cursor.getString(5)))
        }
        cursor.close()
        return list
    }

    // ── User Settings ─────────────────────────────────────

    fun saveSetting(key: String, value: String) {
        val db = writableDatabase
        db.delete("user_settings", "setting_key=?", arrayOf(key))
        val values = ContentValues().apply {
            put("setting_key", key)
            put("setting_value", value)
            put("created_at", System.currentTimeMillis().toString())
        }
        db.insert("user_settings", null, values)
        logEvent("change_setting", "setting", null, "$key=$value")
    }

    fun getSetting(key: String): String? {
        val db = readableDatabase
        val cursor = db.rawQuery("SELECT setting_value FROM user_settings WHERE setting_key=? ORDER BY id DESC LIMIT 1", arrayOf(key))
        val v = if (cursor.moveToFirst()) cursor.getString(0) else null
        cursor.close()
        return v
    }

    // ── Event Log ─────────────────────────────────────────

    fun logEvent(
        eventType: String,
        targetType: String? = null,
        targetId: Int? = null,
        payload: String? = null,
        eventId: String? = null,
        result: String? = null,
        createdAt: Long = System.currentTimeMillis()
    ) {
        val db = writableDatabase
        val values = ContentValues().apply {
            put("event_type", eventType)
            put("target_type", targetType)
            if (targetId != null) put("target_id", targetId)
            if (eventId != null) put("event_id", eventId)
            if (result != null) put("result", result)
            put("payload", payload)
            put("created_at", createdAt.toString())
        }
        db.insert("event_log", null, values)
    }
}
