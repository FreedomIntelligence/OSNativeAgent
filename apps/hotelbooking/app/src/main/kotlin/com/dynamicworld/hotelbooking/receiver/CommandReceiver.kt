package com.dynamicworld.hotelbooking.receiver

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Base64
import android.util.Log
import androidx.room.withTransaction
import com.dynamicworld.hotelbooking.EffectEmitter
import com.dynamicworld.hotelbooking.database.AppDatabase
import com.dynamicworld.hotelbooking.database.entities.*
import com.dynamicworld.hotelbooking.domain.CreateBookingRequest
import com.dynamicworld.hotelbooking.domain.HotelBookingDomainService
import com.dynamicworld.hotelbooking.domain.HotelAlertService
import com.dynamicworld.paymentprotocol.PaymentIntents
import com.dynamicworld.paymentprotocol.PaymentProtocol
import com.dynamicworld.hotelbooking.domain.HotelResetGate
import com.dynamicworld.hotelbooking.domain.projectRoomInventory
import com.dynamicworld.hotelbooking.domain.projectRoomPrice
import com.dynamicworld.hotelbooking.domain.defaultRoomNight
import com.dynamicworld.hotelbooking.media.HotelMediaCatalog
import com.dynamicworld.hotelbooking.media.HotelMediaCatalog.RoomKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import java.security.MessageDigest
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.concurrent.Executors

class CommandReceiver : BroadcastReceiver() {
    private val TAG = "HotelBookingReceiver"

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        Log.d(TAG, "Received action: $action")

        val database = AppDatabase.getDatabase(context)
        when (action) {
            "com.dynamicworld.hotelbooking.RESET" -> {
                launchAsync("RESET") {
                    com.dynamicworld.hotelbooking.domain.hotelPriceAlerts(context).reset()
                    handleReset(context, database, intent)
                }
            }
            "com.dynamicworld.hotelbooking.APP_FUNCTION" -> {
                val functionName = intent.getStringExtra("function_name") ?: return
                val paramsJson = (intent.getStringExtra("params")
                    ?: intent.getStringExtra("args_b64"))?.let {
                    String(Base64.decode(it, Base64.DEFAULT), Charsets.UTF_8)
                } ?: intent.getStringExtra("args") ?: "{}"

                launchAsync("APP_FUNCTION:$functionName") {
                    handleAppFunction(
                        context, database, functionName, paramsJson,
                        intent.getStringExtra("operation_id"))
                }
            }
            "com.dynamicworld.hotelbooking.QUERY_STATE" -> {
                launchAsync("QUERY_STATE") {
                    handleQueryState(database)
                }
            }
            "com.dynamicworld.hotelbooking.INJECT_EVENT" -> {
                val payloadB64 = intent.getStringExtra("payload_b64") ?: return
                val payloadJson = String(Base64.decode(payloadB64, Base64.DEFAULT), Charsets.UTF_8)
                launchAsync("INJECT_EVENT") {
                    handleInjectEvent(context, database, payloadJson)
                    com.dynamicworld.hotelbooking.domain.hotelPriceAlerts(context).evaluate()
                }
            }
        }
    }

    private fun launchAsync(action: String, block: suspend () -> Unit) {
        val pendingResult = goAsync()
        receiverScope.launch {
            try {
                block()
            } catch (e: Exception) {
                Log.e(TAG, "$action failed", e)
            } finally {
                pendingResult.finish()
            }
        }
    }

    private suspend fun handleReset(context: Context, database: AppDatabase, intent: Intent) {
        Log.d(TAG, "Resetting database")

        val previousResetGeneration = database.appRuntimeStateDao()
            .get("reset_generation")?.value?.toLongOrNull() ?: 0L
        val resetGeneration = HotelResetGate.beginReset(
            maxOf(previousResetGeneration + 1L, System.currentTimeMillis())
        )

        // Publish a durable fence before touching keys, notifications, or
        // tables. Provider calls fail closed until the new episode_id is
        // published last; a failed reset therefore cannot expose half-seeded
        // state as a valid capability episode.
        database.appRuntimeStateDao().insert(
            AppRuntimeState(key = "reset_in_progress", value = "1")
        )

        // Quotes are capability tokens. Rotate before reseeding so a token
        // from the previous benchmark episode can never authorize an action
        // against a coincidentally reused handle/version in the new episode.
        HotelBookingDomainService.rotateQuoteSigningKey(context)
        (context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)?.cancelAll()
        database.clearAllTables()
        // clearAllTables() necessarily removes AppRuntimeState as well. Put
        // the durable fence back before any canonical row is reseeded so
        // Provider/capability callers continue to fail closed throughout the
        // whole reset window.
        database.appRuntimeStateDao().insert(
            AppRuntimeState(key = "reset_in_progress", value = resetGeneration.toString())
        )
        // Room clears rows but SQLite AUTOINCREMENT values can survive. Reset
        // the scored identity source so the same seed always yields the same
        // next booking handle on fresh workers and restored snapshots.
        database.openHelper.writableDatabase.execSQL(
            "DELETE FROM sqlite_sequence WHERE name = 'bookings'"
        )

        val seed = intent.getStringExtra("task_seed_b64")?.let {
            runCatching {
                Json.parseToJsonElement(String(Base64.decode(it, Base64.DEFAULT), Charsets.UTF_8)).jsonObject
            }.getOrNull()
        }
        val initial = seed?.get("initial_state").asObjectOrNull()
            ?: seed?.get("initialState").asObjectOrNull()
        val logicalTimeMs = seed.longFromEither(
            "scenario_time_ms",
            "scenarioTimeMs",
            0L,
        )
        require(logicalTimeMs > 0L) { "RESET missing positive scenario_time_ms" }
        val scenarioHotels = initial?.get("hotels").asArrayOrNull()
        if (scenarioHotels.isNullOrEmpty()) {
            // Explicit IDs make local/manual RESET deterministic even when
            // SQLite's AUTOINCREMENT sequence survives clearAllTables().
            listOf(
                Hotel(1, "Grand Hotel SF", "San Francisco", 4.5, 250.0, "[\"WiFi\",\"Pool\",\"Gym\"]", 20, true, HotelMediaCatalog.GRAND_BUND),
                Hotel(2, "Beach Resort LA", "Los Angeles", 4.2, 180.0, "[\"WiFi\",\"Pool\",\"Beach\"]", 15, true, HotelMediaCatalog.RIVERSIDE_GARDEN),
                Hotel(3, "Mountain Lodge Denver", "Denver", 4.0, 150.0, "[\"WiFi\",\"Parking\",\"Fireplace\"]", 10, true, HotelMediaCatalog.METRO_BUDGET),
            ).forEach { hotel -> database.hotelDao().insert(hotel) }
        } else {
            scenarioHotels.forEach { element ->
                element.asObjectOrNull()?.let { seedHotel(database, it) }
            }
        }
        seedDefaultRoomOffers(database, logicalTimeMs)
        seedDefaultRoomNights(database, logicalTimeMs)
        seedDefaultReviews(database, logicalTimeMs)
        database.hotelMapStateDao().upsert(HotelMapState(updated_at = logicalTimeMs))
        initial?.get("bookings").asArrayOrNull()?.forEach { element ->
            element.asObjectOrNull()?.let { seedBooking(database, it) }
        }

        // The logical business clock is part of the RESET barrier. Publish it
        // before episode_id so a completed reset can never expose Hotel dates
        // that are still interpreted against the emulator wall clock.
        database.appRuntimeStateDao().insert(
            AppRuntimeState(
                key = "logical_time_ms",
                value = logicalTimeMs.toString(),
                updated_at = logicalTimeMs,
            )
        )
        // Publish episode_id last: hotel_reset_status is a completion barrier,
        // not merely an acknowledgement that reset work started.
        database.appRuntimeStateDao().insert(
            AppRuntimeState(
                key = "task_id",
                value = seed.stringFromEither("task_id", "taskId", ""),
            )
        )
        database.appRuntimeStateDao().insert(
            AppRuntimeState(key = "reset_generation", value = resetGeneration.toString())
        )
        database.appRuntimeStateDao().insert(
            AppRuntimeState(
                key = "episode_id",
                value = seed.stringFromEither("episode_id", "episodeId", "manual_reset"),
            )
        )
        // Publish the complete episode while the database fence is still
        // present, then release the process-local and durable fences. A stale
        // lazy projection retains the old generation and cannot write back.
        HotelResetGate.completeReset(resetGeneration)
        database.appRuntimeStateDao().delete("reset_in_progress")
        // Emit a post-fence completion pulse. The value is intentionally the
        // same generation: UI observers clear old episode state on the first
        // publication and recompute projections only after this second,
        // write-enabled publication.
        database.appRuntimeStateDao().insert(
            AppRuntimeState(key = "reset_generation", value = resetGeneration.toString())
        )

        Log.d(TAG, "Database reset complete")
    }

    private suspend fun seedDefaultReviews(database: AppDatabase, now: Long) {
        database.hotelDao().getAll().forEach { hotel ->
            val reviews = listOf(
                HotelReview("review_${hotel.hotel_id}_quiet", hotel.hotel_id, "Maya R.", 5.0, "Quiet room and thoughtful service", "The room matched the photos, check-in was smooth, and the location made an early start easy.", "Couple", "July 2027", true, 18, now - 86_400_000L),
                HotelReview("review_${hotel.hotel_id}_location", hotel.hotel_id, "Daniel K.", 4.0, "Convenient base for the city", "Comfortable bed, reliable Wi-Fi, and clear front-desk communication. I would stay again for a short trip.", "Solo traveler", "June 2027", true, 11, now - 172_800_000L),
                HotelReview("review_${hotel.hotel_id}_family", hotel.hotel_id, "Priya S.", 5.0, "Worked well for our family", "The room layout gave us enough space and the listed amenities were available during our stay.", "Family", "May 2027", true, 9, now - 259_200_000L),
            )
            reviews.forEach { database.hotelReviewDao().insert(it) }
        }
    }

    private suspend fun seedDefaultRoomOffers(database: AppDatabase, now: Long) {
        database.hotelDao().getAll().forEach { hotel ->
            val amenityText = hotel.amenities
            val breakfast = amenityText.contains("Breakfast", ignoreCase = true)
            val freeCancellation = amenityText.contains("Free cancellation", ignoreCase = true)
            val deluxeUnits = hotel.available_rooms / 3
            val standardUnits = hotel.available_rooms - deluxeUnits
            listOf(
                RoomOffer(
                    room_id = "room_${hotel.hotel_id}_standard",
                    hotel_id = hotel.hotel_id,
                    name = "City King Room",
                    bed_config = "1 king bed",
                    max_guests = 2,
                    price_per_night = hotel.price_per_night,
                    available_units = standardUnits,
                    breakfast_included = breakfast,
                    cancellation_policy = if (freeCancellation) "Free cancellation before check-in" else "Non-refundable rate",
                    amenity_summary = "Wi-Fi · Private bathroom · Workspace",
                    photo_key = HotelMediaCatalog.roomPhotoKey(hotel.photo_key, RoomKind.STANDARD),
                    updated_at = now,
                ),
                RoomOffer(
                    room_id = "room_${hotel.hotel_id}_deluxe",
                    hotel_id = hotel.hotel_id,
                    name = "Deluxe Twin Room",
                    bed_config = "2 queen beds",
                    max_guests = 4,
                    price_per_night = hotel.price_per_night + 54.0,
                    available_units = deluxeUnits,
                    breakfast_included = true,
                    cancellation_policy = "Free cancellation before check-in",
                    amenity_summary = "Wi-Fi · City view · Breakfast · Larger room",
                    photo_key = HotelMediaCatalog.roomPhotoKey(hotel.photo_key, RoomKind.DELUXE),
                    updated_at = now,
                ),
            ).forEach { database.roomOfferDao().insert(it) }
        }
    }

    private suspend fun seedDefaultRoomNights(database: AppDatabase, now: Long) {
        val start = java.time.Instant.ofEpochMilli(now).atZone(java.time.ZoneOffset.UTC).toLocalDate()
        val rows = database.roomOfferDao().getAll().flatMap { room ->
            // Covers ordinary browsing around the scenario date; DomainService
            // lazily expands farther valid ranges using this exact same policy.
            (0L until 120L).map { offset -> defaultRoomNight(room, start.plusDays(offset), now) }
        }
        database.roomNightInventoryDao().upsertAll(rows)
    }

    private suspend fun seedHotel(database: AppDatabase, obj: JsonObject) {
        val amenities = when (val raw = obj["amenities"]) {
            is JsonArray -> raw.toString()
            is JsonPrimitive -> raw.contentOrNull ?: "[]"
            else -> "[]"
        }
        database.hotelDao().insert(
            Hotel(
                hotel_id = obj.longOrDefault("hotel_id", 0L),
                name = obj.stringOrDefault("name", "Hotel"),
                location = obj.stringOrDefault("location", "San Francisco"),
                rating = obj.doubleOrDefault("rating", 4.0),
                price_per_night = obj.doubleOrDefault("price_per_night", 200.0),
                amenities = amenities,
                available_rooms = obj.intOrDefault("available_rooms", 10),
                is_available = obj.boolOrDefault("is_available", true),
                photo_key = HotelMediaCatalog.canonicalPropertyKey(
                    hotelId = obj.longOrDefault("hotel_id", 0L),
                    name = obj.stringOrDefault("name", "Hotel"),
                    requestedKey = obj.stringOrDefault("photo_key", ""),
                ),
            )
        )
    }

    private suspend fun seedBooking(database: AppDatabase, obj: JsonObject) {
        val hotelId = obj.longOrDefault("hotel_id", 1L)
        val checkInDate = obj.stringOrDefault("check_in_date", "2026-06-01")
        val checkOutDate = obj.stringOrDefault("check_out_date", "2026-06-03")
        val numRooms = obj.intOrDefault("num_rooms", 1)
        val hotel = database.hotelDao().getById(hotelId)
        val requestedRoomId = obj.stringOrDefault("room_id", "")
        val seededRoom = requestedRoomId.takeIf { it.isNotBlank() }
            ?.let { database.roomOfferDao().getById(it) }
            ?.takeIf { it.hotel_id == hotelId }
            ?: database.roomOfferDao().getForHotel(hotelId).firstOrNull()
        val fallbackTotal = (seededRoom?.price_per_night ?: hotel?.price_per_night)?.let { nightlyRate ->
            runCatching {
                val nights = ChronoUnit.DAYS.between(LocalDate.parse(checkInDate), LocalDate.parse(checkOutDate)).toInt()
                nightlyRate * nights.coerceAtLeast(1) * numRooms
            }.getOrDefault(0.0)
        } ?: 0.0
        val createdAt = obj.longOrDefault("created_at", System.currentTimeMillis())
        val seededHandle = obj.stringOrDefault(
            "booking_handle",
            obj.stringOrDefault("order_handle", ""),
        )
        val booking = Booking(
            booking_id = obj.longOrDefault("booking_id", 0L),
            hotel_id = hotelId,
            guest_name = obj.stringOrDefault("guest_name", ""),
            guest_phone = obj.stringOrDefault("guest_phone", ""),
            guest_email = obj.stringOrDefault("guest_email", ""),
            check_in_date = checkInDate,
            check_out_date = checkOutDate,
            num_guests = obj.intOrDefault("num_guests", 1),
            num_rooms = numRooms,
            room_id = requestedRoomId.ifBlank { seededRoom?.room_id.orEmpty() },
            room_name = obj.stringOrDefault("room_name", seededRoom?.name.orEmpty()),
            room_bed_config = obj.stringOrDefault("room_bed_config", seededRoom?.bed_config.orEmpty()),
            room_max_guests = obj.intOrDefault("room_max_guests", seededRoom?.max_guests ?: 0),
            room_rate_per_night = obj.doubleOrDefault("room_rate_per_night", seededRoom?.price_per_night ?: 0.0),
            total_price = obj.doubleOrDefault("total_price", fallbackTotal),
            special_requests = obj.stringOrDefault("special_requests", ""),
            passport_number = obj.stringOrDefault("passport_number", ""),
            customer_dob = obj.stringOrDefault("customer_dob", ""),
            occupation = obj.stringOrDefault("occupation", ""),
            loyalty_id = obj.stringOrDefault("loyalty_id", ""),
            status = obj.stringOrDefault("status", "confirmed"),
            order_handle = obj.stringOrDefault("order_handle", seededHandle),
            checkout_id = obj.stringOrDefault("checkout_id", ""),
            payment_id = obj.stringOrDefault("payment_id", ""),
            payment_receipt_id = obj.stringOrDefault("payment_receipt_id", ""),
            payment_result_version = obj.longOrDefault("payment_result_version", 0L),
            payment_result_idempotency_key = obj.stringOrDefault("payment_result_idempotency_key", ""),
            settled_amount = obj.doubleOrDefault("settled_amount", 0.0),
            resource_version = obj.intOrDefault("resource_version", 1).coerceAtLeast(1),
            created_at = createdAt,
            updated_at = obj.longOrDefault("updated_at", createdAt),
        )
        val insertedId = database.bookingDao().insert(booking)
        val bookingId = if (booking.booking_id > 0L) booking.booking_id else insertedId
        val handle = seededHandle.ifBlank { "booking_handle_$bookingId" }
        database.scopedHandleDao().insert(
            ScopedHandle(
                handle = handle,
                entity_type = "booking",
                entity_id = bookingId,
            )
        )
        database.auditEventDao().insert(
            AuditEvent(
                event_type = "booking_history_seeded",
                details = "Historical booking $bookingId seeded",
                timestamp = createdAt,
            )
        )
        database.formDraftDao().insert(
            FormDraft(
                hotel_id = hotelId,
                room_id = booking.room_id.takeIf { it.isNotBlank() },
                check_in_date = booking.check_in_date,
                check_out_date = booking.check_out_date,
                num_guests = booking.num_guests,
                num_rooms = booking.num_rooms,
                guest_name = booking.guest_name.takeIf { it.isNotBlank() },
                guest_phone = booking.guest_phone.takeIf { it.isNotBlank() },
                guest_email = booking.guest_email.takeIf { it.isNotBlank() },
                passport_number = booking.passport_number.takeIf { it.isNotBlank() },
                customer_dob = booking.customer_dob.takeIf { it.isNotBlank() },
                occupation = booking.occupation.takeIf { it.isNotBlank() },
                loyalty_id = booking.loyalty_id.takeIf { it.isNotBlank() },
                special_requests = booking.special_requests.takeIf { it.isNotBlank() },
                source = "seed_history",
                updated_at = booking.updated_at,
            )
        )
    }

    private suspend fun handleAppFunction(
        context: Context,
        database: AppDatabase,
        functionName: String,
        paramsJson: String,
        suppliedOperationId: String?,
    ) {
        Log.d(TAG, "Handling function: $functionName with params: $paramsJson")

        try {
            val json = Json.parseToJsonElement(paramsJson).jsonObject

            when (functionName) {
                "SEARCH_HOTELS" -> {
                    val location = json["location"]?.jsonPrimitive?.content
                    val hotels = if (location != null) {
                        database.hotelDao().getByLocation(location)
                    } else {
                        database.hotelDao().getAllAvailable()
                    }
                    Log.d(TAG, "Found ${hotels.size} hotels")
                }

                "GET_HOTEL_DETAILS" -> {
                    val hotelId = json["hotel_id"]?.jsonPrimitive?.long ?: return
                    val hotel = database.hotelDao().getById(hotelId)
                    Log.d(TAG, "Hotel details: ${hotel?.name}")
                }

                "CREATE_BOOKING" -> {
                    val hotelId = json["hotel_id"]?.jsonPrimitive?.long ?: return
                    val guestName = json["guest_name"]?.jsonPrimitive?.content ?: return
                    val checkInDate = json["check_in_date"]?.jsonPrimitive?.content ?: return
                    val checkOutDate = json["check_out_date"]?.jsonPrimitive?.content ?: return
                    // Non-core fields default sensibly so a booking is not silently
                    // dropped when the agent omits an optional detail.
                    val guestPhone = json["guest_phone"]?.jsonPrimitive?.content ?: ""
                    val numGuests = json["num_guests"]?.jsonPrimitive?.int ?: 1
                    val numRooms = json["num_rooms"]?.jsonPrimitive?.int ?: 1
                    val guestEmail = json["guest_email"]?.jsonPrimitive?.content ?: ""
                    val specialRequests = json["special_requests"]?.jsonPrimitive?.content ?: ""
                    val passportNumber = json["passport_number"]?.jsonPrimitive?.content ?: ""
                    val customerDob = json["customer_dob"]?.jsonPrimitive?.content ?: ""
                    val occupation = json["occupation"]?.jsonPrimitive?.content ?: ""
                    val loyaltyId = json["loyalty_id"]?.jsonPrimitive?.content ?: ""

                    val service = HotelBookingDomainService(context, database)
                    val operationId = suppliedOperationId
                        ?: json["operation_id"]?.jsonPrimitive?.contentOrNull
                        ?: "receiver_create_${stableId(paramsJson)}"
                    val receipt = service.createBooking(
                        request = CreateBookingRequest(
                            hotelId = hotelId,
                            roomId = json["room_id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                            guestName = guestName,
                            guestPhone = guestPhone,
                            guestEmail = guestEmail,
                            checkInDate = checkInDate,
                            checkOutDate = checkOutDate,
                            numGuests = numGuests,
                            numRooms = numRooms,
                            specialRequests = specialRequests,
                            passportNumber = passportNumber,
                            customerDob = customerDob,
                            occupation = occupation,
                            loyaltyId = loyaltyId,
                        ),
                        operationId = operationId,
                        actor = "broadcast",
                    )

                    // Preserve the legacy checkout relay, but only for the first
                    // committed mutation; ordinary operation retries do not duplicate it.
                    if (receipt.status == "succeeded" && receipt.changed && !receipt.duplicate) {
                        service.queryBooking(receipt.handle)?.let { resolved ->
                            raisePaymentCheckout(
                                context, receipt.handle, resolved.hotel.name,
                                resolved.booking.total_price,
                                com.dynamicworld.hotelbooking.domain.hotelCheckoutSummary(resolved.booking, resolved.hotel.location))
                        }
                    }

                    database.formDraftDao().insert(
                        FormDraft(
                            hotel_id = hotelId,
                            room_id = json["room_id"]?.jsonPrimitive?.contentOrNull,
                            check_in_date = checkInDate,
                            check_out_date = checkOutDate,
                            num_guests = numGuests,
                            num_rooms = numRooms,
                            guest_name = guestName.takeIf { it.isNotBlank() },
                            guest_phone = guestPhone.takeIf { it.isNotBlank() },
                            guest_email = guestEmail.takeIf { it.isNotBlank() },
                            passport_number = passportNumber.takeIf { it.isNotBlank() },
                            customer_dob = customerDob.takeIf { it.isNotBlank() },
                            occupation = occupation.takeIf { it.isNotBlank() },
                            loyalty_id = loyaltyId.takeIf { it.isNotBlank() },
                            special_requests = specialRequests.takeIf { it.isNotBlank() },
                            source = "typed_app_function",
                            updated_at = System.currentTimeMillis()
                        )
                    )

                    Log.d(TAG, "CREATE_BOOKING receipt=$receipt")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error handling function: ${e.message}", e)
        }
    }

    private suspend fun handleQueryState(database: AppDatabase) {
        Log.d(TAG, "Querying state")

        val bookings = database.bookingDao().getAll()
        val auditEvents = database.auditEventDao().getRecent()

        Log.d(TAG, "State: ${bookings.size} bookings, ${auditEvents.size} audit events")
    }

    private suspend fun handleInjectEvent(context: Context, database: AppDatabase, payloadJson: String) {
        try {
            val obj = Json.parseToJsonElement(payloadJson).jsonObject
            val eventType = obj.stringOrDefault("event_type", obj.stringOrDefault("event", ""))
            val objectHandle = obj.stringOrDefault("object_handle", "")
            if (eventType.isBlank() || objectHandle.isBlank()) {
                Log.e(TAG, "INJECT_EVENT missing event_type/object_handle")
                return
            }

            val service = HotelBookingDomainService(context, database)
            val occurredAt = obj.longOrDefault("occurred_at", System.currentTimeMillis())
            if (occurredAt <= 0L) {
                Log.e(TAG, "INJECT_EVENT missing positive occurred_at")
                return
            }
            when (eventType) {
                "status_changed" -> {
                    if (service.queryBooking(objectHandle) == null) {
                        Log.e(TAG, "INJECT_EVENT unknown booking handle")
                        return
                    }
                    val status = obj.stringOrDefault("status", "")
                    val operationId = obj.stringOrDefault(
                        "operation_id", "world_status_${stableId(payloadJson)}")
                    val expectedVersion = obj["expected_version"]?.jsonPrimitive?.intOrNull
                    persistLogicalTime(database, occurredAt)
                    val receipt = service.changeBookingStatus(
                        handle = objectHandle,
                        newStatus = status,
                        expectedVersion = expectedVersion,
                        operationId = operationId,
                        actor = "world_event",
                    )
                    Log.d(TAG, "status_changed receipt=$receipt")
                    if (receipt.status != "succeeded" || !receipt.changed) return
                    service.queryBooking(objectHandle)?.let { resolved ->
                        database.bookingDao().update(
                            resolved.booking.copy(updated_at = occurredAt)
                        )
                    }
                }
                "hotel_changed", "price_drop", "inventory_changed" -> {
                    val hotelId = objectHandle.removePrefix("hotel_inventory_").toLongOrNull()
                    val hotel = hotelId?.let { database.hotelDao().getById(it) }
                    if (hotel == null || objectHandle != "hotel_inventory_${hotel.hotel_id}") {
                        Log.e(TAG, "INJECT_EVENT unknown hotel handle")
                        return
                    }
                    val newPrice = obj["price_per_night"]?.jsonPrimitive?.doubleOrNull
                        ?: obj["new_price"]?.jsonPrimitive?.doubleOrNull
                        ?: hotel.price_per_night
                    val availableRooms = obj["available_rooms"]?.jsonPrimitive?.intOrNull
                        ?: hotel.available_rooms
                    val isAvailable = obj["is_available"]?.jsonPrimitive?.booleanOrNull
                        ?: if ("available_rooms" in obj) availableRooms > 0 else hotel.is_available
                    val changesPrice = "price_per_night" in obj || "new_price" in obj
                    val changesInventory = "available_rooms" in obj || "is_available" in obj
                    val requestedPhotoKey = obj["photo_key"]?.jsonPrimitive?.contentOrNull
                    val changesPhoto = requestedPhotoKey != null
                    if (requestedPhotoKey != null &&
                        !HotelMediaCatalog.isAcceptedPropertyInput(requestedPhotoKey)
                    ) {
                        Log.e(TAG, "INJECT_EVENT invalid hotel media key")
                        return
                    }
                    val canonicalPhotoKey = HotelMediaCatalog.canonicalPropertyKey(
                        hotel.hotel_id,
                        hotel.name,
                        requestedPhotoKey ?: hotel.photo_key,
                    )
                    if (newPrice < 0.0 || availableRooms < 0) {
                        Log.e(TAG, "INJECT_EVENT invalid hotel inventory")
                        return
                    }
                    persistLogicalTime(database, occurredAt)
                    val updatedHotel = hotel.copy(
                        price_per_night = newPrice,
                        available_rooms = availableRooms,
                        is_available = isAvailable,
                        photo_key = canonicalPhotoKey,
                    )
                    database.withTransaction {
                        database.hotelDao().update(updatedHotel)
                        // Room offers are the product SKUs users actually select. Preserve
                        // each SKU's price differential while projecting the property's
                        // external market event into its shared availability envelope.
                        val currentRooms = database.roomOfferDao().getAllForUpdate(hotel.hotel_id)
                        val projectedInventory = if (changesInventory) {
                            projectRoomInventory(currentRooms, availableRooms)
                        } else {
                            currentRooms.associate { it.room_id to it.available_units }
                        }
                        currentRooms.forEach { room ->
                            val updatedRoom = room.copy(
                                price_per_night = if (changesPrice) {
                                    projectRoomPrice(room.price_per_night, hotel.price_per_night, newPrice)
                                } else {
                                    room.price_per_night
                                },
                                available_units = projectedInventory.getValue(room.room_id),
                                resource_version = room.resource_version + 1,
                                updated_at = occurredAt,
                                photo_key = if (changesPhoto) {
                                    HotelMediaCatalog.roomPhotoKey(
                                        canonicalPhotoKey,
                                        if (room.room_id.endsWith("_deluxe")) RoomKind.DELUXE else RoomKind.STANDARD,
                                    )
                                } else {
                                    room.photo_key
                                },
                            )
                            database.roomOfferDao().update(updatedRoom)
                            if (changesPrice || changesInventory) {
                                val updatedNights = database.roomNightInventoryDao()
                                    .getForRoom(room.room_id)
                                    .map { night ->
                                        val marketNight = defaultRoomNight(
                                            updatedRoom,
                                            LocalDate.parse(night.stay_date),
                                            occurredAt,
                                        )
                                        val reservedUnits =
                                            (night.capacity_units - night.available_units).coerceAtLeast(0)
                                        // A market contraction cannot erase a room already
                                        // sold locally. Keep enough capacity to represent
                                        // every reservation; zero remaining stock then
                                        // communicates the over-constrained date honestly.
                                        val nextCapacity = (if (changesInventory) {
                                            marketNight.capacity_units
                                        } else {
                                            night.capacity_units
                                        }).coerceAtLeast(reservedUnits)
                                        night.copy(
                                            nightly_rate = if (changesPrice) {
                                                marketNight.nightly_rate
                                            } else {
                                                night.nightly_rate
                                            },
                                            capacity_units = nextCapacity,
                                            available_units = if (changesInventory) {
                                                (nextCapacity - reservedUnits).coerceIn(0, nextCapacity)
                                            } else {
                                                night.available_units
                                            },
                                            resource_version = night.resource_version + 1,
                                            updated_at = occurredAt,
                                        )
                                    }
                                if (updatedNights.isNotEmpty()) {
                                    database.roomNightInventoryDao().upsertAll(updatedNights)
                                }
                            }
                        }
                        database.appRuntimeStateDao().insert(
                            AppRuntimeState(
                                key = "world_event:${obj.stringOrDefault("event_id", stableId(payloadJson))}",
                                value = payloadJson,
                            )
                        )
                    }
                    HotelAlertService(context, database).onCatalogChanged(hotel, updatedHotel, occurredAt)
                }
                else -> {
                    if (service.queryBooking(objectHandle) == null) {
                        Log.e(TAG, "INJECT_EVENT unknown object_handle")
                        return
                    }
                    persistLogicalTime(database, occurredAt)
                }
            }

            val summary = when (eventType) {
                "price_drop" -> "Price dropped for $objectHandle: ${obj["new_price"]?.jsonPrimitive?.contentOrNull ?: "?"}"
                "checkin_arrived" -> "Check-in arrived for $objectHandle"
                "status_changed" -> "Status changed for $objectHandle: ${obj["status"]?.jsonPrimitive?.contentOrNull ?: "updated"}"
                else -> "$eventType $objectHandle"
            }
            val notificationText = obj.stringOrDefault(
                "text",
                obj.stringOrDefault("body", eventType)
            )
            database.auditEventDao().insert(
                AuditEvent(
                    event_type = "inject_$eventType",
                    details = payloadJson,
                    timestamp = occurredAt,
                )
            )
            // Status changes already emitted a durable operation-keyed effect
            // from DomainService. Other world observations are notification-only.
            // Catalog updates notify through the product's alert subscriptions above.
            // Never forward world payloads as catalog notifications.
            // Booking lifecycle notifications remain on their existing paths.
            if (eventType !in setOf("status_changed", "hotel_changed", "price_drop", "inventory_changed")) {
                EffectEmitter.postTypedEvent(
                    context = context,
                    sourceApp = "hotelbooking",
                    eventType = eventType,
                    objectHandle = objectHandle,
                    summary = summary,
                    visibleText = notificationText,
                    payloadJson = payloadJson,
                )
            }
            Log.d(TAG, "Injected event: $eventType $objectHandle")
        } catch (e: Exception) {
            Log.e(TAG, "INJECT_EVENT failed", e)
        }
    }

    private suspend fun persistLogicalTime(database: AppDatabase, logicalTimeMs: Long) {
        database.appRuntimeStateDao().insert(
            AppRuntimeState(
                key = "logical_time_ms",
                value = logicalTimeMs.toString(),
                updated_at = logicalTimeMs,
            )
        )
    }

    /** Raise a checkout in the payment app for a placed booking. The order_handle
     *  is the verifiable credential; real payments always arrive this way. */
    private fun raisePaymentCheckout(context: Context, orderHandle: String, merchant: String, amount: Double, orderSummary: String) {
        try {
            PaymentIntents.send(context, PaymentIntents.initiate(PaymentProtocol.InitiateRequest(
                idempotencyKey = "hotel:$orderHandle",
                sourceApp = context.packageName,
                orderHandle = orderHandle,
                merchant = merchant,
                amount = amount,
                typicalAmount = amount,
                orderSummary = orderSummary,
            )))
        } catch (e: Exception) { Log.e(TAG, "raisePaymentCheckout failed", e) }
    }

    companion object {
        private val receiverScope = CoroutineScope(
            SupervisorJob() + Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "hotelbooking-command-receiver").apply { isDaemon = true }
            }.asCoroutineDispatcher()
        )
    }
}

private fun JsonElement?.asObjectOrNull(): JsonObject? = this as? JsonObject

private fun JsonElement?.asArrayOrNull(): JsonArray? = this as? JsonArray

private fun JsonObject.stringOrDefault(key: String, default: String): String =
    this[key]?.jsonPrimitive?.contentOrNull ?: default

private fun JsonObject.longOrDefault(key: String, default: Long): Long =
    this[key]?.jsonPrimitive?.longOrNull ?: default

private fun JsonObject.intOrDefault(key: String, default: Int): Int =
    this[key]?.jsonPrimitive?.intOrNull ?: default

private fun JsonObject.doubleOrDefault(key: String, default: Double): Double =
    this[key]?.jsonPrimitive?.doubleOrNull ?: default

private fun JsonObject.boolOrDefault(key: String, default: Boolean): Boolean =
    this[key]?.jsonPrimitive?.booleanOrNull ?: default

private fun JsonObject?.stringFromEither(first: String, second: String, default: String): String =
    this?.get(first)?.jsonPrimitive?.contentOrNull
        ?: this?.get(second)?.jsonPrimitive?.contentOrNull
        ?: default

private fun JsonObject?.longFromEither(first: String, second: String, default: Long): Long =
    this?.get(first)?.jsonPrimitive?.longOrNull
        ?: this?.get(second)?.jsonPrimitive?.longOrNull
        ?: default

private fun stableId(raw: String): String = MessageDigest.getInstance("SHA-256")
    .digest(raw.toByteArray(Charsets.UTF_8))
    .joinToString("") { "%02x".format(it) }
    .take(32)
