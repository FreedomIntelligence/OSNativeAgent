package com.phoneuse.mgaode.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.*

class GaodeDatabase(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

    companion object {
        const val DB_NAME = "gaode.db"
        // v5 adds stable bundled-seed provenance. v4 databases migrate in place.
        const val DB_VERSION = 5
    }

    private fun now(): String = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date())

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS user_favorites (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                poi_id INTEGER NOT NULL,
                poi_name TEXT NOT NULL,
                poi_category TEXT NOT NULL,
                created_at TEXT NOT NULL
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS user_reviews (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                poi_id INTEGER NOT NULL,
                poi_name TEXT NOT NULL,
                content TEXT NOT NULL,
                rating INTEGER NOT NULL DEFAULT 5,
                created_at TEXT NOT NULL
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS search_history (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                query TEXT NOT NULL,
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
            CREATE TABLE IF NOT EXISTS user_settings (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                key TEXT NOT NULL UNIQUE,
                value TEXT NOT NULL
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS browse_history (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                poi_id INTEGER NOT NULL,
                poi_name TEXT NOT NULL,
                poi_category TEXT NOT NULL,
                created_at TEXT NOT NULL
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS controlled_route_state (
                route_id INTEGER NOT NULL,
                mode TEXT NOT NULL,
                eta_minutes INTEGER NOT NULL,
                traffic_level TEXT NOT NULL,
                incident TEXT,
                resource_version INTEGER NOT NULL,
                updated_at TEXT NOT NULL,
                PRIMARY KEY (route_id, mode)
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
        createSeedTables(db)
    }

    // -- Baseline seed tables (added by DMW C1 adaptation, see ADAPTATION.md) --
    private fun createSeedTables(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS seed_pois (
                id INTEGER PRIMARY KEY,
                name TEXT NOT NULL,
                category TEXT NOT NULL DEFAULT '',
                sub_category TEXT NOT NULL DEFAULT '',
                rating REAL NOT NULL DEFAULT 0,
                review_count INTEGER NOT NULL DEFAULT 0,
                address TEXT NOT NULL DEFAULT '',
                phone TEXT NOT NULL DEFAULT '',
                city TEXT NOT NULL DEFAULT '',
                district TEXT NOT NULL DEFAULT '',
                latitude REAL NOT NULL DEFAULT 0,
                longitude REAL NOT NULL DEFAULT 0,
                open_time TEXT NOT NULL DEFAULT '',
                price_range TEXT NOT NULL DEFAULT '',
                distance TEXT NOT NULL DEFAULT '',
                tags TEXT NOT NULL DEFAULT '[]'
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS seed_hotels (
                id INTEGER PRIMARY KEY,
                name TEXT NOT NULL,
                rating REAL NOT NULL DEFAULT 0,
                review_count INTEGER NOT NULL DEFAULT 0,
                rating_text TEXT NOT NULL DEFAULT '',
                type TEXT NOT NULL DEFAULT '',
                price INTEGER NOT NULL DEFAULT 0,
                original_price INTEGER NOT NULL DEFAULT 0,
                address TEXT NOT NULL DEFAULT '',
                distance TEXT NOT NULL DEFAULT '',
                city TEXT NOT NULL DEFAULT '',
                tags TEXT NOT NULL DEFAULT '[]'
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS seed_routes (
                id INTEGER PRIMARY KEY,
                start_name TEXT NOT NULL DEFAULT '',
                end_name TEXT NOT NULL DEFAULT '',
                options TEXT NOT NULL DEFAULT '[]'
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS seed_reviews (
                id INTEGER PRIMARY KEY,
                poi_id INTEGER NOT NULL DEFAULT 0,
                user_name TEXT NOT NULL DEFAULT '',
                content TEXT NOT NULL DEFAULT '',
                rating INTEGER NOT NULL DEFAULT 0,
                date TEXT NOT NULL DEFAULT ''
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS seed_messages (
                id INTEGER PRIMARY KEY,
                title TEXT NOT NULL DEFAULT '',
                content TEXT NOT NULL DEFAULT '',
                time TEXT NOT NULL DEFAULT '',
                type TEXT NOT NULL DEFAULT '',
                read INTEGER NOT NULL DEFAULT 0
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS seed_provenance (
                singleton_id INTEGER PRIMARY KEY CHECK(singleton_id = 1),
                seed_version TEXT NOT NULL,
                seed_schema_version INTEGER NOT NULL,
                database_schema_version INTEGER NOT NULL,
                source TEXT NOT NULL,
                seed_sha256 TEXT NOT NULL,
                reset_generation INTEGER NOT NULL,
                poi_count INTEGER NOT NULL,
                route_count INTEGER NOT NULL
            )
        """)
    }

    private fun dropSeedTables(db: SQLiteDatabase) {
        db.execSQL("DROP TABLE IF EXISTS seed_pois")
        db.execSQL("DROP TABLE IF EXISTS seed_hotels")
        db.execSQL("DROP TABLE IF EXISTS seed_routes")
        db.execSQL("DROP TABLE IF EXISTS seed_reviews")
        db.execSQL("DROP TABLE IF EXISTS seed_messages")
        db.execSQL("DROP TABLE IF EXISTS seed_provenance")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 4) {
            db.execSQL("DROP TABLE IF EXISTS user_favorites")
            db.execSQL("DROP TABLE IF EXISTS user_reviews")
            db.execSQL("DROP TABLE IF EXISTS search_history")
            db.execSQL("DROP TABLE IF EXISTS event_log")
            db.execSQL("DROP TABLE IF EXISTS user_settings")
            db.execSQL("DROP TABLE IF EXISTS browse_history")
            db.execSQL("DROP TABLE IF EXISTS controlled_route_state")
            db.execSQL("DROP TABLE IF EXISTS world_event_ledger")
            dropSeedTables(db)
            onCreate(db)
            return
        }
        if (oldVersion < 5) {
            // The seed rows and user state remain intact. SeedLoader will atomically
            // refresh only baseline-dependent tables because v4 has no provenance.
            createSeedTables(db)
        }
    }

    // ===== Baseline seed / reset (added by DMW C1 adaptation, see ADAPTATION.md) =====

    /** Ensures the APK's current baseline is installed without deleting user-created data. */
    fun ensureBaseline(bundle: SeedBundle): SeedProvenance {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val current = readSeedProvenance(db)
            // Provenance identifies the installed seed version, not a permanent row-count invariant.
            // Live inserts/deletes must survive ordinary reads. Verify counts only immediately
            // after seed installation or an explicit RESET, inside their transaction.
            if (current != null && provenanceMatches(current, bundle)) {
                db.setTransactionSuccessful()
                return current
            }
            clearBaselineDependentData(db)
            insertBaseline(db, bundle.data)
            val provenance = provenance(bundle, current?.resetGeneration ?: 0L)
            writeSeedProvenance(db, provenance)
            check(baselineCountsMatch(db, bundle.data)) { "baseline verification failed" }
            db.setTransactionSuccessful()
            return provenance
        } finally {
            db.endTransaction()
        }
    }

    /**
     * RESET is one sqlite transaction: all mutable/seed state is deleted, the
     * validated bundled seed is replayed, provenance is written, and the reset
     * event becomes the first post-reset event. Package data is never cleared.
     */
    fun resetToBaseline(bundle: SeedBundle): SeedProvenance {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val nextGeneration = (readSeedProvenance(db)?.resetGeneration ?: 0L) + 1L
            clearResetData(db)
            resetAutoIncrementCounters(db)
            insertBaseline(db, bundle.data)
            val provenance = provenance(bundle, nextGeneration)
            writeSeedProvenance(db, provenance)
            insertResetEvent(db, provenance)
            check(baselineCountsMatch(db, bundle.data)) { "RESET baseline verification failed" }
            db.setTransactionSuccessful()
            return provenance
        } finally {
            db.endTransaction()
        }
    }

    fun readSeedProvenance(): SeedProvenance? = readSeedProvenance(readableDatabase)

    private fun readSeedProvenance(db: SQLiteDatabase): SeedProvenance? = db.rawQuery(
        "SELECT seed_version, seed_schema_version, database_schema_version, source," +
            " seed_sha256, reset_generation, poi_count, route_count" +
            " FROM seed_provenance WHERE singleton_id=1 LIMIT 1",
        null,
    ).use { cursor ->
        if (!cursor.moveToFirst()) return@use null
        SeedProvenance(
            seedVersion = cursor.getString(0),
            seedSchemaVersion = cursor.getInt(1),
            databaseSchemaVersion = cursor.getInt(2),
            source = cursor.getString(3),
            seedSha256 = cursor.getString(4),
            resetGeneration = cursor.getLong(5),
            poiCount = cursor.getInt(6),
            routeCount = cursor.getInt(7),
        )
    }

    private fun provenance(bundle: SeedBundle, resetGeneration: Long) = SeedProvenance(
        seedVersion = bundle.data.seedVersion,
        seedSchemaVersion = bundle.data.schemaVersion,
        databaseSchemaVersion = DB_VERSION,
        source = bundle.source,
        seedSha256 = bundle.sha256,
        resetGeneration = resetGeneration,
        poiCount = bundle.data.pois.size,
        routeCount = bundle.data.routes.size,
    )

    private fun provenanceMatches(value: SeedProvenance, bundle: SeedBundle): Boolean =
        value.seedVersion == bundle.data.seedVersion &&
            value.seedSchemaVersion == bundle.data.schemaVersion &&
            value.databaseSchemaVersion == DB_VERSION &&
            value.source == bundle.source &&
            value.seedSha256 == bundle.sha256 &&
            value.poiCount == bundle.data.pois.size &&
            value.routeCount == bundle.data.routes.size

    private fun baselineCountsMatch(db: SQLiteDatabase, seed: SeedData): Boolean =
        rowCount(db, "seed_pois") == seed.pois.size &&
            rowCount(db, "seed_hotels") == seed.hotels.size &&
            rowCount(db, "seed_routes") == seed.routes.size &&
            rowCount(db, "seed_reviews") == seed.reviews.size &&
            rowCount(db, "seed_messages") == seed.messages.size

    private fun rowCount(db: SQLiteDatabase, table: String): Int =
        db.rawQuery("SELECT COUNT(*) FROM $table", null).use { cursor ->
            if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }

    private fun clearBaselineDependentData(db: SQLiteDatabase) {
        listOf(
            "controlled_route_state", "world_event_ledger", "seed_pois", "seed_hotels",
            "seed_routes", "seed_reviews", "seed_messages", "seed_provenance",
        ).forEach { db.delete(it, null, null) }
    }

    private fun clearResetData(db: SQLiteDatabase) {
        listOf(
            "user_favorites", "user_reviews", "search_history", "event_log", "user_settings",
            "browse_history", "controlled_route_state", "world_event_ledger", "seed_pois",
            "seed_hotels", "seed_routes", "seed_reviews", "seed_messages", "seed_provenance",
        ).forEach { db.delete(it, null, null) }
    }

    private fun resetAutoIncrementCounters(db: SQLiteDatabase) {
        // event_log deliberately stays monotonic across RESET: the controller uses
        // its next id as the completion barrier even though old event rows are gone.
        db.delete(
            "sqlite_sequence",
            "name IN (?,?,?,?,?)",
            arrayOf(
                "user_favorites", "user_reviews", "search_history", "user_settings",
                "browse_history",
            ),
        )
    }

    private fun insertBaseline(db: SQLiteDatabase, seed: SeedData) {
        val gson = Gson()
        seed.pois.forEach { p ->
            db.insertOrThrow("seed_pois", null, ContentValues().apply {
                put("id", p.id); put("name", p.name); put("category", p.category)
                put("sub_category", p.subCategory); put("rating", p.rating)
                put("review_count", p.reviewCount); put("address", p.address)
                put("phone", p.phone); put("city", p.city); put("district", p.district)
                put("latitude", p.latitude); put("longitude", p.longitude)
                put("open_time", p.openTime); put("price_range", p.priceRange)
                put("distance", p.distance); put("tags", gson.toJson(p.tags))
            })
        }
        seed.hotels.forEach { h ->
            db.insertOrThrow("seed_hotels", null, ContentValues().apply {
                put("id", h.id); put("name", h.name); put("rating", h.rating)
                put("review_count", h.reviewCount); put("rating_text", h.ratingText)
                put("type", h.type); put("price", h.price); put("original_price", h.originalPrice)
                put("address", h.address); put("distance", h.distance); put("city", h.city)
                put("tags", gson.toJson(h.tags))
            })
        }
        seed.routes.forEach { r ->
            db.insertOrThrow("seed_routes", null, ContentValues().apply {
                put("id", r.id); put("start_name", r.startName); put("end_name", r.endName)
                put("options", gson.toJson(r.options))
            })
        }
        seed.reviews.forEach { r ->
            db.insertOrThrow("seed_reviews", null, ContentValues().apply {
                put("id", r.id); put("poi_id", r.poiId); put("user_name", r.userName)
                put("content", r.content); put("rating", r.rating); put("date", r.date)
            })
        }
        seed.messages.forEach { m ->
            db.insertOrThrow("seed_messages", null, ContentValues().apply {
                put("id", m.id); put("title", m.title); put("content", m.content)
                put("time", m.time); put("type", m.type); put("read", if (m.read) 1 else 0)
            })
        }
    }

    private fun writeSeedProvenance(db: SQLiteDatabase, value: SeedProvenance) {
        db.insertOrThrow("seed_provenance", null, ContentValues().apply {
            put("singleton_id", 1)
            put("seed_version", value.seedVersion)
            put("seed_schema_version", value.seedSchemaVersion)
            put("database_schema_version", value.databaseSchemaVersion)
            put("source", value.source)
            put("seed_sha256", value.seedSha256)
            put("reset_generation", value.resetGeneration)
            put("poi_count", value.poiCount)
            put("route_count", value.routeCount)
        })
    }

    private fun insertResetEvent(db: SQLiteDatabase, value: SeedProvenance) {
        val payload = JSONObject()
            .put("favorite_audit_protocol", "osnativeworld.map_favorite_audit.v1")
            .put("seed_version", value.seedVersion)
            .put("seed_schema_version", value.seedSchemaVersion)
            .put("database_schema_version", value.databaseSchemaVersion)
            .put("source", value.source)
            .put("seed_sha256", value.seedSha256)
            .put("reset_generation", value.resetGeneration)
            .put("poi_count", value.poiCount)
            .put("route_count", value.routeCount)
            .toString()
        db.insertOrThrow("event_log", null, ContentValues().apply {
            put("event_type", "world_reset")
            put("target_type", "world")
            putNull("target_id")
            putNull("event_id")
            put("result", "accepted")
            put("payload", payload)
            put("created_at", now())
        })
    }

    fun readSeedData(): SeedData {
        val gson = Gson()
        val db = readableDatabase
        val stringListType = object : TypeToken<List<String>>() {}.type
        val optionListType = object : TypeToken<List<RouteOption>>() {}.type
        val pois = mutableListOf<POI>()
        db.rawQuery("SELECT id, name, category, sub_category, rating, review_count, address, phone, city, district, latitude, longitude, open_time, price_range, distance, tags FROM seed_pois ORDER BY id", null).use { c ->
            while (c.moveToNext()) pois.add(POI(c.getInt(0), c.getString(1), c.getString(2), c.getString(3), c.getDouble(4), c.getInt(5), c.getString(6), c.getString(7), c.getString(8), c.getString(9), c.getDouble(10), c.getDouble(11), c.getString(12), c.getString(13), c.getString(14), gson.fromJson(c.getString(15), stringListType)))
        }
        val hotels = mutableListOf<Hotel>()
        db.rawQuery("SELECT id, name, rating, review_count, rating_text, type, price, original_price, address, distance, city, tags FROM seed_hotels ORDER BY id", null).use { c ->
            while (c.moveToNext()) hotels.add(Hotel(c.getInt(0), c.getString(1), c.getDouble(2), c.getInt(3), c.getString(4), c.getString(5), c.getInt(6), c.getInt(7), c.getString(8), c.getString(9), c.getString(10), gson.fromJson(c.getString(11), stringListType)))
        }
        val routes = mutableListOf<RouteSet>()
        db.rawQuery("SELECT id, start_name, end_name, options FROM seed_routes ORDER BY id", null).use { c ->
            while (c.moveToNext()) routes.add(RouteSet(c.getInt(0), c.getString(1), c.getString(2), gson.fromJson(c.getString(3), optionListType)))
        }
        val reviews = mutableListOf<Review>()
        db.rawQuery("SELECT id, poi_id, user_name, content, rating, date FROM seed_reviews ORDER BY id", null).use { c ->
            while (c.moveToNext()) reviews.add(Review(c.getInt(0), c.getInt(1), c.getString(2), c.getString(3), c.getInt(4), c.getString(5)))
        }
        val messages = mutableListOf<Message>()
        db.rawQuery("SELECT id, title, content, time, type, read FROM seed_messages ORDER BY id", null).use { c ->
            while (c.moveToNext()) messages.add(Message(c.getInt(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4), c.getInt(5) != 0))
        }
        val provenance = readSeedProvenance(db)
        return SeedData(
            pois = pois,
            hotels = hotels,
            routes = routes,
            reviews = reviews,
            messages = messages,
            seedVersion = provenance?.seedVersion.orEmpty(),
            schemaVersion = provenance?.seedSchemaVersion ?: 0,
        )
    }

    data class RouteLiveState(
        val routeId: Int,
        val mode: String,
        val etaMinutes: Int,
        val trafficLevel: String,
        val incident: String?,
        val resourceVersion: Int,
        val updatedAt: String
    )

    data class WorldEventApplyResult(
        val outcome: String,
        val reason: String? = null,
        val route: RouteLiveState? = null
    )

    private data class LedgerEntry(
        val eventType: String,
        val targetId: Int,
        val payload: String
    )

    fun getRouteLiveState(routeId: Int, mode: String): RouteLiveState? =
        readRouteLiveState(readableDatabase, routeId, mode)

    private fun readRouteLiveState(
        db: SQLiteDatabase,
        routeId: Int,
        mode: String
    ): RouteLiveState? = db.rawQuery(
        "SELECT route_id, mode, eta_minutes, traffic_level, incident, resource_version," +
            " updated_at FROM controlled_route_state WHERE route_id=? AND mode=? LIMIT 1",
        arrayOf(routeId.toString(), mode)
    ).use { cursor ->
        if (!cursor.moveToFirst()) return@use null
        RouteLiveState(
            routeId = cursor.getInt(0),
            mode = cursor.getString(1),
            etaMinutes = cursor.getInt(2),
            trafficLevel = cursor.getString(3),
            incident = if (cursor.isNull(4)) null else cursor.getString(4),
            resourceVersion = cursor.getInt(5),
            updatedAt = cursor.getString(6)
        )
    }

    fun applyRouteUpdateEvent(
        eventId: String,
        routeId: Int,
        requestedMode: String,
        etaMinutes: Int,
        requestedTrafficLevel: String,
        incident: String?,
        logicalTs: Long,
        payload: String
    ): WorldEventApplyResult {
        val db = writableDatabase
        db.beginTransaction()
        try {
            replayResult(db, eventId, routeId, payload)?.let { replay ->
                writeWorldAttempt(db, eventId, routeId, payload, replay.outcome, replay.reason, logicalTs)
                db.setTransactionSuccessful()
                return replay
            }
            val mode = RouteTrafficPolicy.normalizeMode(requestedMode)
                ?: return rejectNewEvent(db, eventId, routeId, payload, "invalid_mode", logicalTs)
                    .also { db.setTransactionSuccessful() }
            val trafficLevel = RouteTrafficPolicy.normalizeTrafficLevel(requestedTrafficLevel)
                ?: return rejectNewEvent(db, eventId, routeId, payload, "invalid_traffic_level", logicalTs)
                    .also { db.setTransactionSuccessful() }
            if (etaMinutes !in 1..1440) {
                return rejectNewEvent(db, eventId, routeId, payload, "invalid_eta_minutes", logicalTs)
                    .also { db.setTransactionSuccessful() }
            }
            val cleanIncident = incident?.trim()?.takeIf { it.isNotEmpty() }
            if (cleanIncident != null && cleanIncident.length > 120) {
                return rejectNewEvent(db, eventId, routeId, payload, "incident_too_long", logicalTs)
                    .also { db.setTransactionSuccessful() }
            }
            val baseEta = baseEtaMinutes(db, routeId, mode)
                ?: return rejectNewEvent(db, eventId, routeId, payload, "route_or_mode_not_found", logicalTs)
                    .also { db.setTransactionSuccessful() }
            val current = readRouteLiveState(db, routeId, mode)
            val currentEta = current?.etaMinutes ?: baseEta
            val currentTraffic = current?.trafficLevel ?: RouteTrafficPolicy.SMOOTH
            val currentIncident = current?.incident
            if (currentEta == etaMinutes && currentTraffic == trafficLevel && currentIncident == cleanIncident) {
                return rejectNewEvent(db, eventId, routeId, payload, "no_change", logicalTs)
                    .also { db.setTransactionSuccessful() }
            }

            val nextVersion = (current?.resourceVersion ?: 0) + 1
            db.insertWithOnConflict(
                "controlled_route_state",
                null,
                ContentValues().apply {
                    put("route_id", routeId)
                    put("mode", mode)
                    put("eta_minutes", etaMinutes)
                    put("traffic_level", trafficLevel)
                    put("incident", cleanIncident)
                    put("resource_version", nextVersion)
                    put("updated_at", logicalTs.toString())
                },
                SQLiteDatabase.CONFLICT_REPLACE
            )
            recordNewEvent(db, eventId, routeId, payload, "accepted", null, logicalTs)
            val updated = readRouteLiveState(db, routeId, mode)
            db.setTransactionSuccessful()
            return WorldEventApplyResult("accepted", route = updated)
        } finally {
            db.endTransaction()
        }
    }

    private fun baseEtaMinutes(db: SQLiteDatabase, routeId: Int, mode: String): Int? {
        val optionsJson = db.rawQuery(
            "SELECT options FROM seed_routes WHERE id=? LIMIT 1",
            arrayOf(routeId.toString())
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null } ?: return null
        val optionType = object : TypeToken<List<RouteOption>>() {}.type
        val options: List<RouteOption> = Gson().fromJson(optionsJson, optionType)
        return options.firstOrNull { it.mode == mode }?.duration
            ?.let(RouteTrafficPolicy::parseDurationMinutes)
    }

    private fun replayResult(
        db: SQLiteDatabase,
        eventId: String,
        routeId: Int,
        payload: String
    ): WorldEventApplyResult? {
        val existing = db.rawQuery(
            "SELECT event_type, target_id, payload FROM world_event_ledger WHERE event_id=?",
            arrayOf(eventId)
        ).use { cursor ->
            if (cursor.moveToFirst()) LedgerEntry(cursor.getString(0), cursor.getInt(1), cursor.getString(2))
            else null
        } ?: return null
        val mode = try { JSONObject(payload).optString("mode") } catch (_: Exception) { "" }
        val route = readRouteLiveState(db, routeId, RouteTrafficPolicy.normalizeMode(mode) ?: mode)
        return if (
            existing.eventType == "route_update" && existing.targetId == routeId && existing.payload == payload
        ) {
            WorldEventApplyResult("duplicate", "event_replayed", route)
        } else {
            WorldEventApplyResult("rejected", "event_id_payload_mismatch", route)
        }
    }

    private fun rejectNewEvent(
        db: SQLiteDatabase,
        eventId: String,
        routeId: Int,
        payload: String,
        reason: String,
        logicalTs: Long
    ): WorldEventApplyResult {
        recordNewEvent(db, eventId, routeId, payload, "rejected", reason, logicalTs)
        val mode = try { JSONObject(payload).optString("mode") } catch (_: Exception) { "" }
        val route = readRouteLiveState(db, routeId, RouteTrafficPolicy.normalizeMode(mode) ?: mode)
        return WorldEventApplyResult("rejected", reason, route)
    }

    private fun recordNewEvent(
        db: SQLiteDatabase,
        eventId: String,
        routeId: Int,
        payload: String,
        outcome: String,
        reason: String?,
        logicalTs: Long
    ) {
        db.insertOrThrow("world_event_ledger", null, ContentValues().apply {
            put("event_id", eventId)
            put("event_type", "route_update")
            put("target_id", routeId)
            put("payload", payload)
            put("outcome", outcome)
            put("reason", reason)
            put("created_at", logicalTs.toString())
        })
        writeWorldAttempt(db, eventId, routeId, payload, outcome, reason, logicalTs)
    }

    private fun writeWorldAttempt(
        db: SQLiteDatabase,
        eventId: String,
        routeId: Int,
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
            put("event_type", "inject_route_update")
            put("target_type", "route")
            put("target_id", routeId)
            put("event_id", eventId)
            put("result", result)
            put("payload", resultPayload)
            put("created_at", logicalTs.toString())
        })
    }

    fun addFavorite(poiId: Int, poiName: String, poiCategory: String) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val startedAtMs = System.currentTimeMillis()
            val cv = ContentValues().apply {
                put("poi_id", poiId)
                put("poi_name", poiName)
                put("poi_category", poiCategory)
                put("created_at", now())
            }
            db.insertOrThrow("user_favorites", null, cv)
            recordFavoriteOperation(db, "add_favorite", poiId, 1, startedAtMs)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun removeFavorite(poiId: Int) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val startedAtMs = System.currentTimeMillis()
            val removed = db.delete("user_favorites", "poi_id = ?", arrayOf(poiId.toString()))
            recordFavoriteOperation(db, "remove_favorite", poiId, removed, startedAtMs)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun recordFavoriteOperation(
        db: SQLiteDatabase,
        operation: String,
        poiId: Int,
        affectedRows: Int,
        startedAtMs: Long,
    ) {
        val payload = JSONObject()
            .put("affected_rows", affectedRows)
            .put("mutation_started_at_ms", startedAtMs)
            .put("observed_at_ms", System.currentTimeMillis())
        db.insertOrThrow("event_log", null, ContentValues().apply {
            put("event_type", operation)
            put("target_type", "poi")
            put("target_id", poiId)
            put("result", "succeeded")
            put("payload", payload.toString())
            put("created_at", now())
        })
    }

    fun isFavorite(poiId: Int): Boolean {
        val cursor = readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM user_favorites WHERE poi_id = ?", arrayOf(poiId.toString())
        )
        val result = if (cursor.moveToFirst()) cursor.getInt(0) > 0 else false
        cursor.close()
        return result
    }

    fun getFavorites(): List<Map<String, Any>> {
        val list = mutableListOf<Map<String, Any>>()
        val cursor = readableDatabase.rawQuery("SELECT * FROM user_favorites ORDER BY id DESC", null)
        while (cursor.moveToNext()) {
            list.add(mapOf(
                "id" to cursor.getInt(cursor.getColumnIndexOrThrow("id")),
                "poi_id" to cursor.getInt(cursor.getColumnIndexOrThrow("poi_id")),
                "poi_name" to cursor.getString(cursor.getColumnIndexOrThrow("poi_name")),
                "poi_category" to cursor.getString(cursor.getColumnIndexOrThrow("poi_category")),
                "created_at" to cursor.getString(cursor.getColumnIndexOrThrow("created_at"))
            ))
        }
        cursor.close()
        return list
    }

    fun addReview(poiId: Int, poiName: String, content: String, rating: Int) {
        val db = writableDatabase
        val cv = ContentValues().apply {
            put("poi_id", poiId)
            put("poi_name", poiName)
            put("content", content)
            put("rating", rating)
            put("created_at", now())
        }
        db.insert("user_reviews", null, cv)
    }

    fun getMyReviews(): List<Map<String, Any>> {
        val list = mutableListOf<Map<String, Any>>()
        val cursor = readableDatabase.rawQuery("SELECT * FROM user_reviews ORDER BY id DESC", null)
        while (cursor.moveToNext()) {
            list.add(mapOf(
                "id" to cursor.getInt(cursor.getColumnIndexOrThrow("id")),
                "poi_id" to cursor.getInt(cursor.getColumnIndexOrThrow("poi_id")),
                "poi_name" to cursor.getString(cursor.getColumnIndexOrThrow("poi_name")),
                "content" to cursor.getString(cursor.getColumnIndexOrThrow("content")),
                "rating" to cursor.getInt(cursor.getColumnIndexOrThrow("rating")),
                "created_at" to cursor.getString(cursor.getColumnIndexOrThrow("created_at"))
            ))
        }
        cursor.close()
        return list
    }

    fun addSearchHistory(query: String) {
        writableDatabase.delete("search_history", "query = ?", arrayOf(query))
        val cv = ContentValues().apply {
            put("query", query)
            put("created_at", now())
        }
        writableDatabase.insert("search_history", null, cv)
    }

    fun getSearchHistory(): List<String> {
        val list = mutableListOf<String>()
        val cursor = readableDatabase.rawQuery(
            "SELECT query FROM search_history ORDER BY id DESC LIMIT 20", null
        )
        while (cursor.moveToNext()) {
            list.add(cursor.getString(0))
        }
        cursor.close()
        return list
    }

    fun clearSearchHistory() {
        writableDatabase.delete("search_history", null, null)
    }

    fun logEvent(
        eventType: String,
        targetType: String?,
        targetId: Int?,
        payload: String?,
        eventId: String? = null,
        result: String? = null,
        createdAt: String = now()
    ) {
        val cv = ContentValues().apply {
            put("event_type", eventType)
            put("target_type", targetType)
            put("target_id", targetId)
            put("event_id", eventId)
            put("result", result)
            put("payload", payload)
            put("created_at", createdAt)
        }
        writableDatabase.insert("event_log", null, cv)
    }

    fun addBrowseHistory(poiId: Int, poiName: String, poiCategory: String) {
        writableDatabase.delete("browse_history", "poi_id = ?", arrayOf(poiId.toString()))
        val cv = ContentValues().apply {
            put("poi_id", poiId)
            put("poi_name", poiName)
            put("poi_category", poiCategory)
            put("created_at", now())
        }
        writableDatabase.insert("browse_history", null, cv)
    }

    fun getBrowseHistory(): List<Map<String, Any>> {
        val list = mutableListOf<Map<String, Any>>()
        val cursor = readableDatabase.rawQuery("SELECT * FROM browse_history ORDER BY id DESC LIMIT 50", null)
        while (cursor.moveToNext()) {
            list.add(mapOf(
                "id" to cursor.getInt(cursor.getColumnIndexOrThrow("id")),
                "poi_id" to cursor.getInt(cursor.getColumnIndexOrThrow("poi_id")),
                "poi_name" to cursor.getString(cursor.getColumnIndexOrThrow("poi_name")),
                "poi_category" to cursor.getString(cursor.getColumnIndexOrThrow("poi_category")),
                "created_at" to cursor.getString(cursor.getColumnIndexOrThrow("created_at"))
            ))
        }
        cursor.close()
        return list
    }

    fun getBrowseHistoryCount(): Int {
        val cursor = readableDatabase.rawQuery("SELECT COUNT(*) FROM browse_history", null)
        val count = if (cursor.moveToFirst()) cursor.getInt(0) else 0
        cursor.close()
        return count
    }

    fun setSetting(key: String, value: String) {
        val cv = ContentValues().apply {
            put("key", key)
            put("value", value)
        }
        writableDatabase.insertWithOnConflict("user_settings", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun getSetting(key: String, default: String = ""): String {
        val cursor = readableDatabase.rawQuery(
            "SELECT value FROM user_settings WHERE key = ?", arrayOf(key)
        )
        val result = if (cursor.moveToFirst()) cursor.getString(0) else default
        cursor.close()
        return result
    }
}
