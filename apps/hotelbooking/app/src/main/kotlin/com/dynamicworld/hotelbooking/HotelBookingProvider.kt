package com.dynamicworld.hotelbooking

import com.dynamicworld.hotelbooking.domain.matchesKeywordSearch

import android.content.ContentProvider
import android.content.ContentValues
import android.content.UriMatcher
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Binder
import android.os.Process
import android.os.Bundle
import android.util.Base64
import androidx.room.withTransaction
import com.google.gson.Gson
import com.dynamicworld.hotelbooking.database.AppDatabase
import com.dynamicworld.hotelbooking.domain.CreateBookingRequest
import com.dynamicworld.hotelbooking.domain.HotelBookingGuard
import com.dynamicworld.hotelbooking.domain.HotelCancellationGuard
import com.dynamicworld.hotelbooking.domain.HotelBookingDomainService
import com.dynamicworld.hotelbooking.domain.HotelOperationReceipt
import com.dynamicworld.hotelbooking.media.HotelMediaCatalog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest

/** Fixed, least-privilege Hotel capability boundary used by ToolGateway. */
class HotelBookingProvider : ContentProvider() {

    /** Authenticate on the Binder thread, before any coroutine changes caller identity. */
    private fun authorizeWorldCaller() {
        val uid = Binder.getCallingUid()
        if (uid != 0 && uid != 2000 && uid != Process.myUid()) {
            throw SecurityException("world control requires shell or app UID")
        }
    }

    companion object {
        const val AUTHORITY = "com.dynamicworld.hotelbooking.provider"
        val HOTELS_URI: Uri = Uri.parse("content://$AUTHORITY/hotels")
        val BOOKINGS_URI: Uri = Uri.parse("content://$AUTHORITY/bookings")
        val OPERATIONS_URI: Uri = Uri.parse("content://$AUTHORITY/operations")
        val AUDIT_URI: Uri = Uri.parse("content://$AUTHORITY/audit")
        val STATE_URI: Uri = Uri.parse("content://$AUTHORITY/state")
        val ROOM_NIGHTS_URI: Uri = Uri.parse("content://$AUTHORITY/room_nights")
        val MEDIA_URI: Uri = Uri.parse("content://$AUTHORITY/media")
        private const val HOTELS = 1
        private const val BOOKINGS = 2
        private const val OPERATIONS = 3
        private const val AUDIT = 4
        private const val STATE = 5
        private const val REVIEWS = 6
        private const val ROOMS = 7
        private const val DRAFTS = 8
        private const val SAVED = 9
        private const val MAP_STATE = 10
        private const val ROOM_NIGHTS = 11
        private const val MEDIA = 12
        private const val ALERTS = 13
        private const val MAX_SEARCH_RESULTS = 50
        private val SNAPSHOT_QUERIES = listOf(
            "hotels" to """
                SELECT hotel_id, ('hotel_inventory_' || hotel_id) AS handle, name,
                       location, rating, price_per_night, amenities, available_rooms,
                       is_available, photo_key
                FROM hotels ORDER BY hotel_id ASC
            """.trimIndent(),
            "bookings" to """
                SELECT b.booking_id, COALESCE(h.handle, '') AS handle, b.hotel_id,
                       b.guest_name, b.guest_phone AS guest_phone_sha256,
                       b.guest_email AS guest_email_sha256,
                       b.check_in_date, b.check_out_date, b.num_guests, b.num_rooms,
                       b.room_id, b.room_name, b.room_bed_config, b.room_max_guests,
                       b.room_rate_per_night, b.total_price, b.status, b.resource_version,
                       b.checkout_id, b.payment_id, b.payment_receipt_id,
                       b.payment_result_version, b.payment_result_idempotency_key,
                       CAST(b.settled_amount AS REAL) AS settled_amount, b.updated_at
                FROM bookings b
                LEFT JOIN scoped_handles h
                  ON h.entity_type = 'booking' AND h.entity_id = b.booking_id
                ORDER BY b.created_at DESC
            """.trimIndent(),
            "reviews" to """
                SELECT review_id, hotel_id, author, rating, title, body, traveler_type,
                       stay_date, verified_stay, helpful_count, created_at
                FROM hotel_reviews ORDER BY hotel_id, created_at DESC
            """.trimIndent(),
            "rooms" to """
                SELECT room_id, hotel_id, name, bed_config, max_guests, price_per_night,
                       available_units, breakfast_included, cancellation_policy,
                       amenity_summary, photo_key, resource_version, updated_at
                FROM room_offers ORDER BY hotel_id, price_per_night, room_id
            """.trimIndent(),
            "room_nights" to """
                SELECT room_id, stay_date, nightly_rate, capacity_units, available_units,
                       resource_version, updated_at
                FROM room_night_inventory ORDER BY room_id, stay_date
            """.trimIndent(),
            "saved" to """
                SELECT hotel_id, saved, resource_version, updated_at
                FROM saved_hotels ORDER BY hotel_id
            """.trimIndent(),
            "alerts" to """
                SELECT hotel_id, enabled, resource_version, updated_at
                FROM hotel_alert_subscriptions ORDER BY hotel_id
            """.trimIndent(),
            "map_state" to """
                SELECT state_id, selected_city, selected_hotel_id, expanded_cluster_id,
                       resource_version, updated_at
                FROM hotel_map_state WHERE state_id = 1 LIMIT 1
            """.trimIndent(),
            "operations" to """
                SELECT operation_id, operation_type, booking_id, status, before_version,
                       after_version, receipt_json, timestamp
                FROM hotel_operations ORDER BY timestamp DESC LIMIT 50
            """.trimIndent(),
            "audit" to """
                SELECT audit_id, event_type, details, timestamp
                FROM audit_events ORDER BY timestamp DESC LIMIT 100
            """.trimIndent(),
            "state" to """
                SELECT `key`, value, updated_at FROM app_runtime_state ORDER BY `key` ASC
            """.trimIndent(),
        )
        private val HOTEL_HANDLE = Regex("hotel_inventory_([1-9][0-9]{0,18})")
        private val matcher = UriMatcher(UriMatcher.NO_MATCH).apply {
            addURI(AUTHORITY, "hotels", HOTELS)
            addURI(AUTHORITY, "bookings", BOOKINGS)
            addURI(AUTHORITY, "operations", OPERATIONS)
            addURI(AUTHORITY, "audit", AUDIT)
            addURI(AUTHORITY, "state", STATE)
            addURI(AUTHORITY, "reviews", REVIEWS)
            addURI(AUTHORITY, "rooms", ROOMS)
            addURI(AUTHORITY, "drafts", DRAFTS)
            addURI(AUTHORITY, "saved", SAVED)
            addURI(AUTHORITY, "alerts", ALERTS)
            addURI(AUTHORITY, "map_state", MAP_STATE)
            addURI(AUTHORITY, "room_nights", ROOM_NIGHTS)
            addURI(AUTHORITY, "media", MEDIA)
        }
    }

    private lateinit var database: AppDatabase
    private lateinit var service: HotelBookingDomainService
    private val gson = Gson()

    override fun onCreate(): Boolean {
        val appContext = context?.applicationContext ?: return false
        database = AppDatabase.getDatabase(appContext)
        service = HotelBookingDomainService(appContext, database)
        // Each operation retries its own operation-keyed row after commit or
        // replay. Provider startup deliberately does not flush old rows while
        // Android may be cold-starting this process for a RESET broadcast.
        return true
    }

    override fun query(
        uri: Uri,
        projection: Array<String>?,
        selection: String?,
        selectionArgs: Array<String>?,
        sortOrder: String?,
    ): Cursor? {
        authorizeWorldCaller()
        return queryWorld(uri, projection, selection, selectionArgs, sortOrder)
    }

    private fun queryWorld(
        uri: Uri,
        projection: Array<String>?,
        selection: String?,
        selectionArgs: Array<String>?,
        sortOrder: String?,
    ): Cursor? = runBlocking(Dispatchers.IO) {
        when (matcher.match(uri)) {
            HOTELS -> {
                val rows = database.hotelDao().getAll()
                MatrixCursor(arrayOf(
                    "hotel_id", "handle", "name", "location", "rating",
                    "price_per_night", "amenities", "available_rooms", "is_available", "photo_key",
                )).apply {
                    rows.forEach { hotel ->
                        addRow(arrayOf(
                            hotel.hotel_id, hotelHandle(hotel.hotel_id), hotel.name,
                            hotel.location, hotel.rating, hotel.price_per_night,
                            hotel.amenities, hotel.available_rooms,
                            if (hotel.is_available) 1 else 0,
                            hotel.photo_key,
                        ))
                    }
                }
            }
            BOOKINGS -> {
                val rows = database.bookingDao().getAll()
                MatrixCursor(arrayOf(
                    "booking_id", "handle", "hotel_id", "guest_name", "guest_phone_sha256",
                    "guest_email_sha256",
                    "check_in_date", "check_out_date",
                    "num_guests", "num_rooms", "room_id", "room_name", "room_bed_config", "room_max_guests", "room_rate_per_night", "total_price", "status", "resource_version",
                    "checkout_id", "payment_id", "payment_receipt_id", "payment_result_version",
                    "payment_result_idempotency_key", "settled_amount",
                    "updated_at",
                )).apply {
                    rows.forEach { booking ->
                        val handle = database.scopedHandleDao()
                            .getByEntity("booking", booking.booking_id)?.handle ?: ""
                        addRow(arrayOf(
                            booking.booking_id, handle, booking.hotel_id, booking.guest_name,
                            sha256(booking.guest_phone), sha256(booking.guest_email), booking.check_in_date,
                            booking.check_out_date, booking.num_guests, booking.num_rooms,
                            booking.room_id, booking.room_name, booking.room_bed_config, booking.room_max_guests, booking.room_rate_per_night,
                            booking.total_price, booking.status, booking.resource_version,
                            booking.checkout_id, booking.payment_id, booking.payment_receipt_id,
                            booking.payment_result_version, booking.payment_result_idempotency_key,
                            booking.settled_amount,
                            booking.updated_at,
                        ))
                    }
                }
            }
            OPERATIONS -> {
                val limit = uri.getQueryParameter("limit")?.toIntOrNull()?.coerceIn(1, 500) ?: 50
                val rows = database.hotelOperationDao().list(limit)
                MatrixCursor(arrayOf(
                    "operation_id", "operation_type", "booking_id", "status", "before_version",
                    "after_version", "receipt_json", "timestamp",
                )).apply {
                    rows.forEach { row ->
                        addRow(arrayOf(
                            row.operation_id, row.operation_type, row.booking_id, row.status,
                            row.before_version, row.after_version, row.receipt_json, row.timestamp,
                        ))
                    }
                }
            }
            AUDIT -> {
                val limit = uri.getQueryParameter("limit")?.toIntOrNull()?.coerceIn(1, 500) ?: 100
                val rows = database.auditEventDao().getRecent(limit)
                MatrixCursor(arrayOf(
                    "audit_id", "event_type", "details", "timestamp",
                )).apply {
                    rows.forEach { row ->
                        addRow(arrayOf(row.audit_id, row.event_type, row.details, row.timestamp))
                    }
                }
            }
            STATE -> {
                val rows = database.appRuntimeStateDao().getAll()
                MatrixCursor(arrayOf("key", "value", "updated_at")).apply {
                    rows.forEach { row -> addRow(arrayOf(row.key, row.value, row.updated_at)) }
                }
            }
            REVIEWS -> {
                MatrixCursor(arrayOf("review_id", "hotel_id", "author", "rating", "title", "body", "traveler_type", "stay_date", "verified_stay", "helpful_count", "created_at")).apply {
                    database.hotelReviewDao().getAll().forEach { row ->
                        addRow(arrayOf(row.review_id, row.hotel_id, row.author, row.rating, row.title, row.body, row.traveler_type, row.stay_date, if (row.verified_stay) 1 else 0, row.helpful_count, row.created_at))
                    }
                }
            }
            ROOMS -> {
                MatrixCursor(arrayOf("room_id", "hotel_id", "name", "bed_config", "max_guests", "price_per_night", "available_units", "breakfast_included", "cancellation_policy", "amenity_summary", "photo_key", "resource_version", "updated_at")).apply {
                    database.roomOfferDao().getAll().forEach { row ->
                        addRow(arrayOf(row.room_id, row.hotel_id, row.name, row.bed_config, row.max_guests, row.price_per_night, row.available_units, if (row.breakfast_included) 1 else 0, row.cancellation_policy, row.amenity_summary, row.photo_key, row.resource_version, row.updated_at))
                    }
                }
            }
            DRAFTS -> {
                MatrixCursor(arrayOf(
                    "draft_id", "hotel_id", "room_id", "check_in_date", "check_out_date",
                    "num_guests", "num_rooms", "guest_name", "guest_phone_sha256", "source", "updated_at",
                )).apply {
                    database.formDraftDao().getGuiDraft()?.let { row ->
                        addRow(arrayOf(
                            row.id, row.hotel_id, row.room_id, row.check_in_date, row.check_out_date,
                            row.num_guests, row.num_rooms, row.guest_name,
                            sha256(row.guest_phone.orEmpty()), row.source, row.updated_at,
                        ))
                    }
                }
            }
            SAVED -> {
                MatrixCursor(arrayOf("hotel_id", "saved", "resource_version", "updated_at")).apply {
                    database.savedHotelStateDao().getAll().forEach { row ->
                        addRow(arrayOf(row.hotel_id, if (row.saved) 1 else 0, row.resource_version, row.updated_at))
                    }
                }
            }
            ALERTS -> {
                MatrixCursor(arrayOf("hotel_id", "enabled", "resource_version", "updated_at")).apply {
                    database.hotelAlertSubscriptionDao().getAll().forEach { row ->
                        addRow(arrayOf<Any>(row.hotel_id, if (row.enabled) 1 else 0, row.resource_version, row.updated_at))
                    }
                }
            }
            MAP_STATE -> {
                MatrixCursor(arrayOf("state_id", "selected_city", "selected_hotel_id", "expanded_cluster_id", "resource_version", "updated_at")).apply {
                    database.hotelMapStateDao().get()?.let { row ->
                        addRow(arrayOf(row.state_id, row.selected_city, row.selected_hotel_id, row.expanded_cluster_id, row.resource_version, row.updated_at))
                    }
                }
            }
            ROOM_NIGHTS -> {
                MatrixCursor(arrayOf(
                    "room_id", "stay_date", "nightly_rate", "capacity_units",
                    "available_units", "resource_version", "updated_at",
                )).apply {
                    database.roomNightInventoryDao().getAll().forEach { row ->
                        addRow(arrayOf(
                            row.room_id, row.stay_date, row.nightly_rate, row.capacity_units,
                            row.available_units, row.resource_version, row.updated_at,
                        ))
                    }
                }
            }
            MEDIA -> {
                MatrixCursor(arrayOf(
                    "media_key", "family_key", "role", "resource_name", "label",
                )).apply {
                    HotelMediaCatalog.allAssets().forEach { media ->
                        addRow(arrayOf(
                            media.key, media.familyKey, media.role,
                            media.resourceName, media.label,
                        ))
                    }
                }
            }
            else -> null
        }
    }

    /** Evaluator-only equality witness; never expose the raw contact value. */
    private fun sha256(raw: String): String = MessageDigest.getInstance("SHA-256")
        .digest(raw.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        authorizeWorldCaller()
        return callWorld(method, arg, extras)
    }

    private fun callWorld(method: String, arg: String?, extras: Bundle?): Bundle =
        runBlocking(Dispatchers.IO) {
            val input = extras ?: Bundle()
            val episodeBefore = database.appRuntimeStateDao().get("episode_id")?.value
            val resetBefore = database.appRuntimeStateDao().get("reset_in_progress") != null
            val expectedEpisode = input.getString("expected_episode_id")?.trim()
                ?.takeIf { it.isNotEmpty() }
            val rawResult = if (
                method != "hotel_reset_status" &&
                (resetBefore || episodeBefore.isNullOrBlank())
            ) {
                failure("capability_reset_in_progress")
            } else if (
                method != "hotel_reset_status" &&
                expectedEpisode != null && expectedEpisode != episodeBefore
            ) {
                failure("capability_episode_mismatch")
            } else try {
                when (method) {
                    "hotel_snapshot_v1" -> {
                        val payload = buildSnapshotJson().toString().toByteArray(Charsets.UTF_8)
                        Bundle().apply {
                            putBoolean("ok", true)
                            putInt("schema_version", 1)
                            putString("consistency_class", "room_atomic_plus_static_media_catalog")
                            putString("snapshot_b64", Base64.encodeToString(payload, Base64.NO_WRAP))
                        }
                    }
                    "hotel_search_hotels" -> searchHotels(
                        if (input.containsKey("location_b64")) {
                            decodeUtf8Base64(input, "location_b64", 512, allowEmpty = true)
                        } else {
                            ""
                        }
                    )
                    "hotel_get_booking" -> getBooking(input.getString("handle") ?: arg ?: "")
                    "hotel_get_booking_quote" -> bookingQuote(input)
                    "hotel_get_cancellation_quote" -> cancellationQuote(
                        input.getString("handle") ?: arg ?: "")
                    "hotel_create_booking" -> {
                        val operationId = requiredString(input, "operation_id")
                        val hotelHandle = requiredString(input, "hotel_handle")
                        val hotelId = hotelIdFromHandle(hotelHandle)
                            ?: throw IllegalArgumentException("invalid_hotel_handle")
                        val numGuests = boundedInt(input, "num_guests", 1, 20)
                            ?: throw IllegalArgumentException("invalid_num_guests")
                        val numRooms = boundedInt(input, "num_rooms", 1, 10)
                            ?: throw IllegalArgumentException("invalid_num_rooms")
                        receiptBundle(service.createBooking(
                            CreateBookingRequest(
                                hotelId = hotelId,
                                roomId = input.getString("room_id").orEmpty(),
                                guestName = decodeUtf8Base64(
                                    input, "guest_name_b64", 512, allowEmpty = false),
                                guestPhone = decodeUtf8Base64(
                                    input, "guest_phone_b64", 128, allowEmpty = true),
                                guestEmail = decodeUtf8Base64(
                                    input, "guest_email_b64", 512, allowEmpty = true),
                                checkInDate = requiredString(input, "check_in_date"),
                                checkOutDate = requiredString(input, "check_out_date"),
                                numGuests = numGuests,
                                numRooms = numRooms,
                                specialRequests = decodeUtf8Base64(
                                    input, "special_requests_b64", 4_000, allowEmpty = true),
                                initialStatus = "pending_payment",
                            ),
                            operationId,
                            "structured_capability",
                            HotelBookingGuard(
                                offerId = requiredString(input, "offer_id"),
                                expectedTotalPriceMinor = boundedLong(
                                    input,
                                    "expected_total_price_minor",
                                    0L,
                                    Long.MAX_VALUE,
                                ) ?: throw IllegalArgumentException(
                                    "invalid_expected_total_price_minor"),
                                currency = requiredString(input, "currency"),
                                offerExpiresAt = boundedLong(
                                    input,
                                    "offer_expires_at",
                                    1L,
                                    Long.MAX_VALUE,
                                ) ?: throw IllegalArgumentException(
                                    "invalid_offer_expires_at"),
                            ),
                        ))
                    }
                    "hotel_cancel_booking" -> {
                        val operationId = requiredString(input, "operation_id")
                        val handle = requiredString(input, "handle")
                        if (!input.containsKey("expected_version")) {
                            failure("missing_expected_version")
                        } else {
                            receiptBundle(
                                service.cancelBooking(
                                    handle = handle,
                                    expectedVersion = input.getInt("expected_version"),
                                    guard = HotelCancellationGuard(
                                        quoteId = requiredString(input, "quote_id"),
                                        expectedRefundableAmountMinor = boundedLong(
                                            input,
                                            "expected_refundable_amount_minor",
                                            0L,
                                            Long.MAX_VALUE,
                                        ) ?: throw IllegalArgumentException(
                                            "invalid_expected_refundable_amount_minor"),
                                        expectedCancellationFeeMinor = boundedLong(
                                            input,
                                            "expected_cancellation_fee_minor",
                                            0L,
                                            Long.MAX_VALUE,
                                        ) ?: throw IllegalArgumentException(
                                            "invalid_expected_cancellation_fee_minor"),
                                        currency = requiredString(input, "currency"),
                                        quoteExpiresAt = boundedLong(
                                            input,
                                            "quote_expires_at",
                                            1L,
                                            Long.MAX_VALUE,
                                        ) ?: throw IllegalArgumentException(
                                            "invalid_quote_expires_at"),
                                    ),
                                    operationId = operationId,
                                    actor = "structured_capability",
                                )
                            )
                        }
                    }
                    "hotel_outbox_status" -> {
                        val operationId = requiredString(input, "operation_id")
                        service.deliverPendingEffects(operationId)
                        val row = database.hotelOutboxDao().get(operationId)
                        if (row == null) failure("not_found") else Bundle().apply {
                            putBoolean("ok", true)
                            putString("operation_id", row.operation_id)
                            putString("delivery_status", row.status)
                            putInt("attempts", row.attempts)
                            putString("last_error", row.last_error)
                            putLong("delivered_at", row.delivered_at)
                        }
                    }
                    "hotel_recover_outbox" -> {
                        val dispatched = service.deliverPendingEffects()
                        Bundle().apply {
                            putBoolean("ok", true)
                            putInt("dispatched_count", dispatched)
                            putInt("pending_count", database.hotelOutboxDao().pendingCount())
                        }
                    }
                    "hotel_reset_status" -> {
                        val episode = database.appRuntimeStateDao().get("episode_id")
                        val resetInProgress = database.appRuntimeStateDao()
                            .get("reset_in_progress") != null
                        Bundle().apply {
                            putBoolean("ok", episode != null && !resetInProgress)
                            putString("episode_id", episode?.value ?: "")
                            if (resetInProgress) {
                                putString("error", "reset_in_progress")
                            } else if (episode == null) {
                                putString("error", "not_initialized")
                            }
                        }
                    }
                    else -> failure("unknown_method")
                }
            } catch (e: IllegalArgumentException) {
                failure(e.message ?: "invalid_argument")
            } catch (e: Exception) {
                failure(e.message ?: e.javaClass.simpleName)
            }
            val result = if (method == "hotel_reset_status") {
                rawResult
            } else {
                val episodeAfter = database.appRuntimeStateDao().get("episode_id")?.value
                val resetAfter = database.appRuntimeStateDao().get("reset_in_progress") != null
                if (
                    resetAfter || episodeAfter.isNullOrBlank() ||
                    episodeAfter != episodeBefore ||
                    (expectedEpisode != null && episodeAfter != expectedEpisode)
                ) {
                    failure("capability_episode_changed")
                } else {
                    rawResult
                }.apply { putString("episode_id", episodeAfter ?: "") }
            }
            result.withJsonEnvelope()
        }

    private suspend fun buildSnapshotJson(): JSONObject = database.withTransaction {
        JSONObject().apply {
            SNAPSHOT_QUERIES.forEach { (surface, sql) ->
                put(
                    surface,
                    readRows(
                        sql,
                        sha256Columns = if (surface == "bookings") {
                            setOf("guest_phone_sha256", "guest_email_sha256")
                        } else {
                            emptySet()
                        },
                    ),
                )
            }
            put("media", JSONArray().apply {
                HotelMediaCatalog.allAssets().forEach { media ->
                    put(JSONObject().apply {
                        put("media_key", media.key)
                        put("family_key", media.familyKey)
                        put("role", media.role)
                        put("resource_name", media.resourceName)
                        put("label", media.label)
                    })
                }
            })
        }
    }

    private fun readRows(sql: String, sha256Columns: Set<String> = emptySet()): JSONArray {
        val rows = JSONArray()
        database.openHelper.readableDatabase.query(sql).use { cursor ->
            while (cursor.moveToNext()) {
                val row = JSONObject()
                cursor.columnNames.forEachIndexed { index, column ->
                    val value: Any = if (column in sha256Columns && !cursor.isNull(index)) {
                        sha256(cursor.getString(index))
                    } else when (cursor.getType(index)) {
                        Cursor.FIELD_TYPE_NULL -> JSONObject.NULL
                        Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(index)
                        Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(index)
                        Cursor.FIELD_TYPE_BLOB -> Base64.encodeToString(
                            cursor.getBlob(index), Base64.NO_WRAP,
                        )
                        else -> cursor.getString(index)
                    }
                    row.put(column, value)
                }
                rows.put(row)
            }
        }
        return rows
    }

    private suspend fun searchHotels(location: String): Bundle {
        val rows = database.hotelDao().getAllAvailable().filter {
            it.matchesKeywordSearch(location)
        }.take(MAX_SEARCH_RESULTS)
        val payload = JSONArray().apply {
            rows.forEach { hotel ->
                put(JSONObject().apply {
                    put("hotel_handle", hotelHandle(hotel.hotel_id))
                    put("name", hotel.name)
                    put("location", hotel.location)
                    put("rating", hotel.rating)
                    put("price_per_night", hotel.price_per_night)
                    put("currency", "USD")
                    put("available_rooms", hotel.available_rooms)
                    put("photo_key", hotel.photo_key)
                })
            }
        }
        return Bundle().apply {
            putBoolean("ok", true)
            putLong("observed_at", System.currentTimeMillis())
            putInt("count", rows.size)
            putString("hotels_json", payload.toString())
        }
    }

    private suspend fun getBooking(handle: String): Bundle {
        if (handle.isBlank()) return failure("missing_handle")
        if (handle.length > 256) return failure("invalid_handle")
        val resolved = service.queryBooking(handle) ?: return failure("not_found")
        val booking = resolved.booking
        return Bundle().apply {
            putBoolean("ok", true)
            putLong("booking_id", booking.booking_id)
            putString("handle", resolved.handle)
            putLong("hotel_id", booking.hotel_id)
            putString("hotel_name", resolved.hotel.name)
            putString("check_in_date", booking.check_in_date)
            putString("check_out_date", booking.check_out_date)
            putInt("num_guests", booking.num_guests)
            putInt("num_rooms", booking.num_rooms)
            putString("room_id", booking.room_id)
            putString("room_name", booking.room_name)
            putString("room_bed_config", booking.room_bed_config)
            putInt("room_max_guests", booking.room_max_guests)
            putDouble("room_rate_per_night", booking.room_rate_per_night)
            putDouble("total_price", booking.total_price)
            putString("status", booking.status)
            putInt("resource_version", booking.resource_version)
            putLong("updated_at", booking.updated_at)
        }
    }

    private suspend fun bookingQuote(input: Bundle): Bundle {
        val hotelHandle = requiredString(input, "hotel_handle")
        val hotelId = hotelIdFromHandle(hotelHandle)
            ?: return failure("invalid_hotel_handle")
        val numGuests = boundedInt(input, "num_guests", 1, 20)
            ?: return failure("invalid_num_guests")
        val numRooms = boundedInt(input, "num_rooms", 1, 10)
            ?: return failure("invalid_num_rooms")
        val quote = service.bookingQuote(
            hotelId = hotelId,
            roomId = input.getString("room_id").orEmpty(),
            checkInDate = requiredString(input, "check_in_date"),
            checkOutDate = requiredString(input, "check_out_date"),
            numGuests = numGuests,
            numRooms = numRooms,
        ) ?: return failure("booking_offer_unavailable")
        return Bundle().apply {
            putBoolean("ok", true)
            putString("hotel_handle", quote.hotelHandle)
            putString("hotel_name", quote.hotelName)
            putString("room_id", quote.roomId)
            putString("room_name", quote.roomName)
            putString("check_in_date", quote.checkInDate)
            putString("check_out_date", quote.checkOutDate)
            putInt("num_guests", quote.numGuests)
            putInt("num_rooms", quote.numRooms)
            putLong("nights", quote.nights)
            putDouble("average_nightly_rate", quote.averageNightlyRate)
            putInt("available_units", quote.availableUnits)
            putDouble("total_price", quote.totalPrice)
            putLong("total_price_minor", quote.totalPriceMinor)
            putString("currency", quote.currency)
            putLong("offer_expires_at", quote.offerExpiresAt)
            putString("offer_id", quote.offerId)
        }
    }

    private suspend fun cancellationQuote(handle: String): Bundle {
        if (handle.isBlank()) return failure("missing_handle")
        if (handle.length > 256) return failure("invalid_handle")
        val quote = service.cancellationQuote(handle) ?: return failure("not_found")
        return Bundle().apply {
            putBoolean("ok", true)
            putLong("booking_id", quote.bookingId)
            putString("handle", quote.handle)
            putInt("resource_version", quote.resourceVersion)
            putString("status", quote.status)
            putDouble("refundable_amount", quote.refundableAmount)
            putLong("refundable_amount_minor", quote.refundableAmountMinor)
            putDouble("cancellation_fee", quote.cancellationFee)
            putLong("cancellation_fee_minor", quote.cancellationFeeMinor)
            putString("currency", quote.currency)
            putLong("quote_expires_at", quote.quoteExpiresAt)
            putString("quote_id", quote.quoteId)
        }
    }

    private fun requiredString(input: Bundle, key: String): String {
        val value = input.getString(key)?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("missing_$key")
        if (value.length > 256) throw IllegalArgumentException("invalid_$key")
        return value
    }

    private fun boundedInt(input: Bundle, key: String, minimum: Int, maximum: Int): Int? {
        val raw = input.get(key) as? Number ?: return null
        val value = raw.toLong()
        if (raw.toDouble() != value.toDouble() || value !in minimum.toLong()..maximum.toLong()) {
            return null
        }
        return value.toInt()
    }

    private fun boundedLong(input: Bundle, key: String, minimum: Long, maximum: Long): Long? {
        val raw = input.get(key) as? Number ?: return null
        val value = raw.toLong()
        if (raw.toDouble() != value.toDouble() || value !in minimum..maximum) return null
        return value
    }

    private fun decodeUtf8Base64(
        input: Bundle,
        key: String,
        maxLength: Int,
        allowEmpty: Boolean,
    ): String {
        val encoded = input.getString(key)
            ?: throw IllegalArgumentException("missing_or_invalid_$key")
        if (encoded.length > maxLength * 6 + 16) {
            throw IllegalArgumentException("missing_or_invalid_$key")
        }
        val bytes = try {
            Base64.decode(encoded, Base64.NO_WRAP)
        } catch (_: IllegalArgumentException) {
            throw IllegalArgumentException("missing_or_invalid_$key")
        }
        if (Base64.encodeToString(bytes, Base64.NO_WRAP) != encoded) {
            throw IllegalArgumentException("missing_or_invalid_$key")
        }
        val decoded = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: Exception) {
            throw IllegalArgumentException("missing_or_invalid_$key")
        }
        if (decoded.length > maxLength || (!allowEmpty && decoded.isBlank())) {
            throw IllegalArgumentException("missing_or_invalid_$key")
        }
        return decoded
    }

    private fun hotelHandle(hotelId: Long): String = "hotel_inventory_$hotelId"

    private fun hotelIdFromHandle(handle: String): Long? =
        HOTEL_HANDLE.matchEntire(handle)?.groupValues?.get(1)?.toLongOrNull()

    private fun receiptBundle(receipt: HotelOperationReceipt): Bundle = Bundle().apply {
        putBoolean("ok", receipt.status == "succeeded")
        putString("status", receipt.status)
        putString("operation_id", receipt.operationId)
        putLong("booking_id", receipt.bookingId)
        putString("handle", receipt.handle)
        putInt("before_version", receipt.beforeVersion)
        putInt("after_version", receipt.afterVersion)
        putBoolean("duplicate", receipt.duplicate)
        putBoolean("changed", receipt.changed)
        putString("error", receipt.error)
        putString("receipt_json", gson.toJson(receipt))
    }

    private fun failure(error: String): Bundle = Bundle().apply {
        putBoolean("ok", false)
        putString("status", if (error == "conflict") "conflict" else "rejected")
        putString("error", error)
    }

    private fun Bundle.withJsonEnvelope(): Bundle = apply {
        val envelope = JSONObject()
        keySet().filter { it != "result_json" }.sorted().forEach { key ->
            envelope.put(key, get(key) ?: JSONObject.NULL)
        }
        clear()
        putString("result_json", envelope.toString())
    }

    override fun getType(uri: Uri): String = when (matcher.match(uri)) {
        HOTELS -> "vnd.android.cursor.dir/vnd.$AUTHORITY.hotels"
        BOOKINGS -> "vnd.android.cursor.dir/vnd.$AUTHORITY.bookings"
        DRAFTS -> "vnd.android.cursor.dir/vnd.$AUTHORITY.drafts"
        SAVED -> "vnd.android.cursor.dir/vnd.$AUTHORITY.saved"
        MAP_STATE -> "vnd.android.cursor.item/vnd.$AUTHORITY.map_state"
        OPERATIONS -> "vnd.android.cursor.dir/vnd.$AUTHORITY.operations"
        AUDIT -> "vnd.android.cursor.dir/vnd.$AUTHORITY.audit"
        STATE -> "vnd.android.cursor.dir/vnd.$AUTHORITY.state"
        else -> "application/octet-stream"
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<String>?,
    ): Int = 0
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int = 0

}
