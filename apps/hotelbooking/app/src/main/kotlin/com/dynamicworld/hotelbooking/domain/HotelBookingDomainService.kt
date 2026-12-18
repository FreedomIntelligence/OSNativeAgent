package com.dynamicworld.hotelbooking.domain

import android.content.Context
import android.content.Intent
import androidx.room.withTransaction
import com.google.gson.Gson
import com.dynamicworld.hotelbooking.EffectEmitter
import com.dynamicworld.hotelbooking.database.AppDatabase
import com.dynamicworld.hotelbooking.database.entities.AppRuntimeState
import com.dynamicworld.hotelbooking.database.entities.AuditEvent
import com.dynamicworld.hotelbooking.database.entities.Booking
import com.dynamicworld.hotelbooking.database.entities.Hotel
import com.dynamicworld.hotelbooking.database.entities.HotelOperationRecord
import com.dynamicworld.hotelbooking.database.entities.HotelOutboxRecord
import com.dynamicworld.hotelbooking.database.entities.ScopedHandle
import com.dynamicworld.hotelbooking.database.entities.RoomNightInventory
import com.dynamicworld.hotelbooking.database.entities.RoomOffer
import com.dynamicworld.paymentprotocol.PaymentProtocol
import com.dynamicworld.paymentprotocol.PaymentIntents
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.roundToLong

data class CreateBookingRequest(
    val hotelId: Long,
    val roomId: String = "",
    val guestName: String,
    val guestPhone: String = "",
    val guestEmail: String = "",
    val checkInDate: String,
    val checkOutDate: String,
    val numGuests: Int = 1,
    val numRooms: Int = 1,
    val specialRequests: String = "",
    val passportNumber: String = "",
    val customerDob: String = "",
    val occupation: String = "",
    val loyaltyId: String = "",
    val initialStatus: String = "pending_payment",
)

data class ResolvedBooking(
    val handle: String,
    val booking: Booking,
    val hotel: Hotel,
)

data class HotelBookingQuote(
    val hotelId: Long,
    val hotelHandle: String,
    val hotelName: String,
    val roomId: String = "",
    val roomName: String = "",
    val checkInDate: String,
    val checkOutDate: String,
    val numGuests: Int,
    val numRooms: Int,
    val nights: Long,
    val averageNightlyRate: Double,
    val availableUnits: Int,
    val totalPrice: Double,
    val totalPriceMinor: Long,
    val currency: String = "USD",
    val offerExpiresAt: Long,
    val offerId: String,
)

data class HotelBookingGuard(
    val offerId: String,
    val expectedTotalPriceMinor: Long,
    val currency: String,
    val offerExpiresAt: Long,
)

data class HotelCancellationQuote(
    val handle: String,
    val bookingId: Long,
    val resourceVersion: Int,
    val status: String,
    val refundableAmount: Double,
    val refundableAmountMinor: Long,
    val cancellationFee: Double,
    val cancellationFeeMinor: Long,
    val currency: String = "USD",
    val quoteExpiresAt: Long,
    val quoteId: String,
)

data class HotelCancellationGuard(
    val quoteId: String,
    val expectedRefundableAmountMinor: Long,
    val expectedCancellationFeeMinor: Long,
    val currency: String,
    val quoteExpiresAt: Long,
)

data class HotelOperationReceipt(
    val operationId: String,
    val operationType: String,
    val bookingId: Long,
    val handle: String = "",
    val status: String,
    val beforeVersion: Int = 0,
    val afterVersion: Int = 0,
    val duplicate: Boolean = false,
    val changed: Boolean = false,
    val error: String = "",
)

/**
 * Single Hotel business mutation boundary shared by GUI, legacy receiver and
 * structured Agent capability. Every externally retryable operation is
 * idempotent and every update uses an optimistic resource version.
 */
class HotelBookingDomainService(
    private val context: Context,
    private val database: AppDatabase,
    private val paymentDispatch: (Context, Intent) -> Boolean = PaymentIntents::send,
    private val effectDispatch: (HotelOutboxRecord) -> Unit = { row -> EffectEmitter.emit(
        context, PACKAGE_NAME, row.effect_type, row.object_handle, row.summary, row.source, row.created_at) },
    private val evaluateAlerts: suspend () -> Unit = { com.dynamicworld.pricealerts.PriceAlerts(context, HotelAlertSource(context, database)).evaluate() },
) {
    private val gson = Gson()

    private suspend fun resolveRoomOffer(hotelId: Long, requestedRoomId: String) =
        requestedRoomId.trim().let { requested ->
            if (requested.isEmpty()) {
                // Compatibility boundary for legacy benchmark tasks authored before
                // RoomOffer existed. A concrete but stale room identity must never
                // silently fall back to a different product.
                database.roomOfferDao().getForHotel(hotelId).firstOrNull()
            } else {
                database.roomOfferDao().getById(requested)
                    ?.takeIf { it.hotel_id == hotelId }
            }
        }

    private suspend fun ensureRoomNightRange(
        room: RoomOffer,
        checkInDate: String,
        checkOutDate: String,
        expectedResetGeneration: Long? = null,
    ): List<RoomNightInventory> {
        val writeGeneration = HotelResetGate.captureWriteGeneration() ?: return emptyList()
        if (database.appRuntimeStateDao().get("reset_in_progress") != null) return emptyList()
        val databaseGeneration = database.appRuntimeStateDao().get("reset_generation")
            ?.value?.toLongOrNull()
        if (expectedResetGeneration != null && databaseGeneration != expectedResetGeneration) {
            return emptyList()
        }
        val checkIn = runCatching { LocalDate.parse(checkInDate) }.getOrNull() ?: return emptyList()
        val checkOut = runCatching { LocalDate.parse(checkOutDate) }.getOrNull() ?: return emptyList()
        val nights = ChronoUnit.DAYS.between(checkIn, checkOut).takeIf { it in 1L..365L }
            ?: return emptyList()
        val current = database.roomNightInventoryDao().getRange(room.room_id, checkInDate, checkOutDate)
        val existingDates = current.map { it.stay_date }.toSet()
        val now = logicalWorldTimeMillis()
        val missingDates = (0L until nights)
            .map(checkIn::plusDays)
            .filterNot { it.toString() in existingDates }
        val missing = missingDates.map { date ->
            val default = defaultRoomNight(room, date, now)
            val migratedReserved = database.bookingDao()
                .reservedUnitsForNight(room.room_id, date.toString())
            default.copy(
                capacity_units = default.capacity_units.coerceAtLeast(migratedReserved),
                available_units = (default.capacity_units - migratedReserved).coerceAtLeast(0),
            )
        }
        if (missing.isNotEmpty()) {
            database.withTransaction {
                check(HotelResetGate.mayCommit(writeGeneration)) {
                    "hotel_reset_generation_changed"
                }
                check(database.appRuntimeStateDao().get("reset_in_progress") == null) {
                    "hotel_reset_in_progress"
                }
                check(
                    expectedResetGeneration == null ||
                        database.appRuntimeStateDao().get("reset_generation")
                            ?.value?.toLongOrNull() == expectedResetGeneration
                ) { "hotel_ui_reset_generation_changed" }
                database.roomNightInventoryDao().upsertAll(missing)
            }
        }
        return database.roomNightInventoryDao().getRange(room.room_id, checkInDate, checkOutDate)
    }

    suspend fun roomStayProjections(
        hotelId: Long,
        checkInDate: String,
        checkOutDate: String,
        expectedResetGeneration: Long? = null,
    ): List<RoomStayProjection> = database.roomOfferDao().getForHotel(hotelId).mapNotNull { room ->
        projectRoomStay(room, checkInDate, checkOutDate,
            ensureRoomNightRange(
                room, checkInDate, checkOutDate, expectedResetGeneration))
    }

    suspend fun allHotelStayProjections(
        checkInDate: String,
        checkOutDate: String,
        expectedResetGeneration: Long? = null,
    ): Map<Long, List<RoomStayProjection>> = database.hotelDao().getAll().associate { hotel ->
        hotel.hotel_id to roomStayProjections(
            hotel.hotel_id, checkInDate, checkOutDate, expectedResetGeneration)
    }

    suspend fun queryBooking(handle: String): ResolvedBooking? {
        val scoped = database.scopedHandleDao().getByHandle(handle)
            ?.takeIf { it.entity_type == "booking" } ?: return null
        val booking = database.bookingDao().getById(scoped.entity_id) ?: return null
        val hotel = database.hotelDao().getById(booking.hotel_id) ?: return null
        return ResolvedBooking(scoped.handle, booking, hotel)
    }

    suspend fun bookingQuote(
        hotelId: Long,
        roomId: String = "",
        checkInDate: String,
        checkOutDate: String,
        numGuests: Int,
        numRooms: Int,
        nowMillis: Long = System.currentTimeMillis(),
    ): HotelBookingQuote? {
        val hotel = database.hotelDao().getById(hotelId) ?: return null
        val room = resolveRoomOffer(hotelId, roomId) ?: return null
        val stay = projectRoomStay(room, checkInDate, checkOutDate,
            ensureRoomNightRange(room, checkInDate, checkOutDate)) ?: return null
        val nights = stay.nights
        if (
            numGuests < 1 || numRooms < 1 ||
            !hotel.is_available || numRooms > stay.availableUnits || numGuests > room.max_guests * numRooms
        ) {
            return null
        }
        val totalMinor = moneyMinor(stay.totalPerRoom * numRooms)
        val unsigned = HotelBookingQuote(
            hotelId = hotel.hotel_id,
            hotelHandle = hotelHandle(hotel.hotel_id),
            hotelName = hotel.name,
            roomId = room.room_id,
            roomName = room.name,
            checkInDate = checkInDate,
            checkOutDate = checkOutDate,
            numGuests = numGuests,
            numRooms = numRooms,
            nights = nights,
            averageNightlyRate = stay.averageNightlyRate,
            availableUnits = stay.availableUnits,
            totalPrice = totalMinor / 100.0,
            totalPriceMinor = totalMinor,
            offerExpiresAt = HotelQuoteLifetime.expiresAt(nowMillis),
            offerId = "",
        )
        return unsigned.copy(offerId = signBookingQuote(unsigned))
    }

    /**
     * Stable research-world cancellation policy: before the logical UTC
     * check-in date, a live booking is fully refundable with no fee;
     * on/after check-in it is
     * non-refundable and the fee equals total price. Cancelled bookings have
     * no remaining refund or fee. Currency is USD for the seeded inventory.
     */
    suspend fun cancellationQuote(
        handle: String,
        wallNowMillis: Long = System.currentTimeMillis(),
    ): HotelCancellationQuote? {
        val resolved = queryBooking(handle) ?: return null
        val booking = resolved.booking
        val logicalNowMillis = logicalWorldTimeMillis()
        val (refundableMinor, feeMinor) = cancellationTerms(booking, logicalNowMillis)
        // Capability-token TTL is runtime metadata, so it remains on the
        // Android wall clock. Only the cancellation business date is logical.
        val expiresAt = HotelQuoteLifetime.expiresAt(wallNowMillis)
        val unsigned = HotelCancellationQuote(
            handle = resolved.handle,
            bookingId = booking.booking_id,
            resourceVersion = booking.resource_version,
            status = booking.status,
            refundableAmount = refundableMinor / 100.0,
            refundableAmountMinor = refundableMinor,
            cancellationFee = feeMinor / 100.0,
            cancellationFeeMinor = feeMinor,
            quoteExpiresAt = expiresAt,
            quoteId = "",
        )
        return unsigned.copy(quoteId = signQuote(unsigned))
    }

    private fun cancellationTerms(booking: Booking, logicalNowMillis: Long): Pair<Long, Long> =
        runCatching {
            hotelCancellationTermsAtLogicalTime(
                status = booking.status,
                totalPrice = booking.total_price,
                checkInDate = booking.check_in_date,
                logicalTimeMs = logicalNowMillis,
            )
        }.getOrDefault(0L to moneyMinor(booking.total_price))

    suspend fun createBooking(
        request: CreateBookingRequest,
        operationId: String,
        actor: String,
        guard: HotelBookingGuard? = null,
    ): HotelOperationReceipt {
        val concreteRoom = resolveRoomOffer(request.hotelId, request.roomId)
        if (concreteRoom != null) {
            ensureRoomNightRange(concreteRoom, request.checkInDate, request.checkOutDate)
        }
        val fingerprint = fingerprint("create_booking", mapOf(
            "request" to request,
            "guard" to guard,
        ))
        val result = database.withTransaction {
            database.hotelOperationDao().get(operationId)?.let {
                return@withTransaction replayOrReject(it, "create_booking", fingerprint)
            }
            if (operationId.isBlank()) {
                return@withTransaction persistFailure(
                    operationId, "create_booking", 0L, fingerprint, "missing_operation_id")
            }
            val hotel = database.hotelDao().getById(request.hotelId)
                ?: return@withTransaction persistFailure(
                    operationId, "create_booking", 0L, fingerprint, "hotel_not_found")
            val room = resolveRoomOffer(request.hotelId, request.roomId)
                ?: return@withTransaction persistFailure(operationId, "create_booking", 0L, fingerprint, "room_not_found")
            if (request.guestName.isBlank() || request.numGuests < 1 || request.numRooms < 1) {
                return@withTransaction persistFailure(
                    operationId, "create_booking", 0L, fingerprint, "invalid_booking")
            }
            if (request.numGuests > room.max_guests * request.numRooms) {
                return@withTransaction persistFailure(operationId, "create_booking", 0L, fingerprint, "room_occupancy_exceeded")
            }
            val nights = runCatching {
                ChronoUnit.DAYS.between(
                    LocalDate.parse(request.checkInDate), LocalDate.parse(request.checkOutDate))
            }.getOrDefault(0L)
            if (nights <= 0L) {
                return@withTransaction persistFailure(
                    operationId, "create_booking", 0L, fingerprint, "invalid_date_range")
            }
            val stay = projectRoomStay(
                room,
                request.checkInDate,
                request.checkOutDate,
                database.roomNightInventoryDao().getRange(
                    room.room_id, request.checkInDate, request.checkOutDate),
            ) ?: return@withTransaction persistFailure(
                operationId, "create_booking", 0L, fingerprint, "date_inventory_unavailable")
            if (!hotel.is_available || request.numRooms > stay.availableUnits) {
                return@withTransaction persistFailure(
                    operationId, "create_booking", 0L, fingerprint, "insufficient_inventory")
            }
            if (guard != null) {
                val offerError = validateBookingGuard(
                    hotel,
                    request,
                    guard,
                    nights,
                    nowMillis = System.currentTimeMillis(),
                )
                if (offerError != null) {
                    return@withTransaction persistFailure(
                        operationId,
                        "create_booking",
                        0L,
                        fingerprint,
                        offerError,
                    )
                }
            }
            val handle = "booking_handle_${stableId(operationId)}"
            val now = System.currentTimeMillis()
            val reservedNights = database.roomNightInventoryDao().reserveRange(
                room.room_id, request.checkInDate, request.checkOutDate, request.numRooms, now)
            if (reservedNights.toLong() != nights) {
                throw IllegalStateException("room_night_reservation_invariant")
            }
            val bookingId = database.bookingDao().insert(
                Booking(
                    hotel_id = hotel.hotel_id,
                    guest_name = request.guestName,
                    guest_phone = request.guestPhone,
                    guest_email = request.guestEmail,
                    check_in_date = request.checkInDate,
                    check_out_date = request.checkOutDate,
                    num_guests = request.numGuests,
                    num_rooms = request.numRooms,
                    room_id = room.room_id,
                    room_name = room.name,
                    room_bed_config = room.bed_config,
                    room_max_guests = room.max_guests,
                    room_rate_per_night = stay.averageNightlyRate,
                    total_price = stay.totalPerRoom * request.numRooms,
                    special_requests = request.specialRequests,
                    passport_number = request.passportNumber,
                    customer_dob = request.customerDob,
                    occupation = request.occupation,
                    loyalty_id = request.loyaltyId,
                    status = request.initialStatus,
                    order_handle = handle,
                    resource_version = 1,
                    inventory_reserved = true,
                    created_at = now,
                    updated_at = now,
                )
            )
            val committedBooking = requireNotNull(database.bookingDao().getById(bookingId))
            val checkout = PaymentProtocol.InitiateRequest("hotel:$handle", PACKAGE_NAME, handle, hotel.name,
                committedBooking.total_price, committedBooking.total_price, hotelCheckoutSummary(committedBooking, hotel.location))
            database.appRuntimeStateDao().insert(AppRuntimeState("hotel_checkout_v1:$handle", gson.toJson(checkout)))
            database.scopedHandleDao().insert(ScopedHandle(handle, "booking", bookingId))
            database.auditEventDao().insert(
                AuditEvent(
                    event_type = "booking_created",
                    details = gson.toJson(mapOf(
                        "operation_id" to operationId,
                        "booking_id" to bookingId,
                        "handle" to handle,
                        "actor" to actor,
                    )),
                )
            )
            val receipt = HotelOperationReceipt(
                operationId, "create_booking", bookingId, handle, "succeeded",
                beforeVersion = 0, afterVersion = 1, changed = true)
            database.hotelOperationDao().insert(receiptRecord(receipt, fingerprint))
            database.hotelOutboxDao().insert(
                HotelOutboxRecord(
                    operation_id = operationId,
                    effect_type = "booking_created",
                    object_handle = handle,
                    summary = "Hotel booking created at ${hotel.name}",
                    source = actor,
                )
            )
            receipt
        }
        deliverPendingEffects(operationId)
        evaluateAlerts()
        return result
    }

    suspend fun cancelBooking(
        handle: String,
        expectedVersion: Int,
        guard: HotelCancellationGuard,
        operationId: String,
        actor: String,
    ): HotelOperationReceipt {
        val fingerprint = fingerprint("cancel_booking", mapOf(
            "handle" to handle,
            "expected_version" to expectedVersion,
            "quote_id" to guard.quoteId,
            "expected_cancellation_fee_minor" to guard.expectedCancellationFeeMinor,
            "currency" to guard.currency,
            "quote_expires_at" to guard.quoteExpiresAt,
        ))
        val result = database.withTransaction {
            database.hotelOperationDao().get(operationId)?.let {
                return@withTransaction replayOrReject(it, "cancel_booking", fingerprint)
            }
            val resolved = resolveInTransaction(handle)
                ?: return@withTransaction persistFailure(
                    operationId, "cancel_booking", 0L, fingerprint, "not_found")
            val booking = resolved.booking
            if (booking.resource_version != expectedVersion) {
                return@withTransaction persistFailure(
                    operationId, "cancel_booking", booking.booking_id, fingerprint, "conflict",
                    booking.resource_version, booking.resource_version, handle)
            }
            val quoteError = validateCancellationGuard(
                resolved,
                guard,
                wallNowMillis = System.currentTimeMillis(),
                logicalNowMillis = logicalWorldTimeMillis(),
            )
            if (quoteError != null) {
                return@withTransaction persistFailure(
                    operationId,
                    "cancel_booking",
                    booking.booking_id,
                    fingerprint,
                    quoteError,
                    booking.resource_version,
                    booking.resource_version,
                    handle,
                )
            }
            if (booking.status == "cancelled") {
                val receipt = HotelOperationReceipt(
                    operationId, "cancel_booking", booking.booking_id, handle, "succeeded",
                    booking.resource_version, booking.resource_version, changed = false)
                database.hotelOperationDao().insert(receiptRecord(receipt, fingerprint))
                return@withTransaction receipt
            }
            val targetStatus = if (
                booking.status in setOf("paid", "confirmed") &&
                guard.expectedRefundableAmountMinor > 0L
            ) "refund_pending" else "cancelled"
            val updated = booking.copy(
                status = targetStatus,
                resource_version = booking.resource_version + 1,
                inventory_reserved = false,
                updated_at = System.currentTimeMillis(),
            )
            if (booking.inventory_reserved) {
                releaseBookingInventory(booking, System.currentTimeMillis())
            }
            database.bookingDao().update(updated)
            if (booking.status in setOf("pending", "pending_payment")) {
                queueCheckoutWithdrawal(booking, "Hotel reservation cancelled by user")
            }
            if (targetStatus == "refund_pending" && booking.payment_id.isNotBlank()) {
                queueFullRefund(booking, guard.expectedRefundableAmountMinor / 100.0, "Hotel booking cancelled by user")
            }
            database.auditEventDao().insert(
                AuditEvent(
                    event_type = "booking_cancelled",
                    details = gson.toJson(mapOf(
                        "operation_id" to operationId,
                        "booking_id" to booking.booking_id,
                        "handle" to handle,
                        "actor" to actor,
                        "status" to targetStatus,
                    )),
                )
            )
            val receipt = HotelOperationReceipt(
                operationId, "cancel_booking", booking.booking_id, handle, "succeeded",
                booking.resource_version, updated.resource_version, changed = true)
            database.hotelOperationDao().insert(receiptRecord(receipt, fingerprint))
            database.hotelOutboxDao().insert(
                HotelOutboxRecord(
                    operation_id = operationId,
                    effect_type = "booking_cancelled",
                    object_handle = handle,
                    summary = "Hotel booking cancelled",
                    source = actor,
                )
            )
            receipt
        }
        deliverPendingEffects(operationId)
        evaluateAlerts()
        return result
    }

    /** Applies a signed Payment callback to a persisted hotel booking. */
    suspend fun applyPaymentResult(
        callback: PaymentProtocol.CallbackResult,
        actor: String = "payment_app",
    ): HotelOperationReceipt {
        val operationId = callback.idempotencyKey
        val normalized = callback.status
        val requestFingerprint = fingerprint("payment_result", callback)
        val (receipt, shouldEmit) = database.withTransaction {
            database.hotelOperationDao().get(operationId)?.let {
                return@withTransaction replayOrReject(it, "payment_result", requestFingerprint) to false
            }
            val booking = database.bookingDao().getByHandle(callback.orderHandle)
                ?: return@withTransaction persistFailure(
                    operationId, "payment_result", 0L, requestFingerprint, "not_found") to false
            if (kotlin.math.abs(callback.amount - booking.total_price) > 0.01) {
                return@withTransaction persistFailure(
                    operationId, "payment_result", booking.booking_id, requestFingerprint,
                    "amount_mismatch", booking.resource_version, booking.resource_version,
                    callback.orderHandle,
                ) to false
            }
            if (booking.checkout_id.isNotBlank() && booking.checkout_id != callback.checkoutId) {
                return@withTransaction persistFailure(
                    operationId, "payment_result", booking.booking_id, requestFingerprint,
                    "checkout_mismatch", booking.resource_version, booking.resource_version,
                    callback.orderHandle,
                ) to false
            }
            if (callback.version <= booking.payment_result_version) {
                return@withTransaction persistFailure(
                    operationId, "payment_result", booking.booking_id, requestFingerprint,
                    "stale_payment_result", booking.resource_version, booking.resource_version,
                    callback.orderHandle,
                ) to false
            }
            if (normalized == "paid" && booking.status == "refunded") return@withTransaction persistFailure(
                operationId, "payment_result", booking.booking_id, requestFingerprint, "payment_state_conflict",
                booking.resource_version, booking.resource_version, callback.orderHandle) to false
            val now = System.currentTimeMillis()
            fun Booking.withPaymentProof(): Booking = copy(
                checkout_id = callback.checkoutId,
                payment_id = callback.paymentId,
                payment_receipt_id = callback.receiptId,
                payment_result_version = callback.version,
                payment_result_idempotency_key = callback.idempotencyKey,
                settled_amount = if (normalized in setOf("paid", "refunded")) callback.amount else settled_amount,
            )
            val updated = when (normalized) {
                "paid" -> if (booking.status in setOf("cancelled", "failed", "refund_pending")) {
                    val late = booking.withPaymentProof().copy(status = "refund_pending", inventory_reserved = false,
                        resource_version = booking.resource_version + 1, updated_at = now)
                    queueFullRefund(late, callback.amount, "Payment arrived after booking cancellation")
                    late
                } else booking.withPaymentProof().copy(
                    status = if (booking.status == "confirmed") "confirmed" else "paid",
                    inventory_reserved = if (booking.inventory_reserved) {
                        true
                    } else {
                        if (!reserveBookingInventory(booking, now)) {
                            return@withTransaction persistFailure(
                                operationId, "payment_result", booking.booking_id,
                                requestFingerprint, "insufficient_inventory",
                                booking.resource_version, booking.resource_version,
                                callback.orderHandle,
                            ) to false
                        }
                        true
                    },
                    resource_version = booking.resource_version + 1,
                    updated_at = now,
                )
                "declined" -> {
                    if (booking.status != "pending_payment") return@withTransaction persistFailure(
                        operationId, "payment_result", booking.booking_id, requestFingerprint,
                        "payment_state_conflict", booking.resource_version, booking.resource_version, callback.orderHandle) to false
                    database.appRuntimeStateDao().insert(AppRuntimeState("hotel_payment_problem_v1:${booking.order_handle}", "declined"))
                    booking.withPaymentProof().copy(status = "pending_payment",
                        resource_version = booking.resource_version + 1, updated_at = now)
                }
                "failed", "expired", "cancelled" -> {
                    if (booking.inventory_reserved) releaseBookingInventory(booking, now)
                    booking.withPaymentProof().copy(
                        status = if (booking.status == "cancelled") "cancelled" else "failed",
                        inventory_reserved = false,
                        resource_version = booking.resource_version + 1,
                        updated_at = now,
                    )
                }
                "refunded" -> {
                    if (booking.inventory_reserved) releaseBookingInventory(booking, now)
                    booking.withPaymentProof().copy(
                        status = "refunded",
                        inventory_reserved = false,
                        resource_version = booking.resource_version + 1,
                        updated_at = now,
                    )
                }
                else -> return@withTransaction persistFailure(
                    operationId, "payment_result", booking.booking_id,
                    requestFingerprint, "invalid_payment_status",
                ) to false
            }
            database.bookingDao().update(updated)
            if (normalized in setOf("paid", "refunded")) database.appRuntimeStateDao().delete("hotel_payment_problem_v1:${booking.order_handle}")
            database.auditEventDao().insert(AuditEvent(
                event_type = "booking_payment_result",
                details = gson.toJson(mapOf(
                    "booking_id" to booking.booking_id,
                    "order_handle" to callback.orderHandle,
                    "checkout_id" to callback.checkoutId,
                    "payment_id" to callback.paymentId,
                    "amount" to callback.amount,
                    "version" to callback.version,
                    "receipt_id" to callback.receiptId,
                    "idempotency_key" to callback.idempotencyKey,
                    "status" to normalized,
                    "actor" to actor,
                )),
            ))
            val committed = HotelOperationReceipt(
                operationId = operationId,
                operationType = "payment_result",
                bookingId = booking.booking_id,
                handle = callback.orderHandle,
                status = "succeeded",
                beforeVersion = booking.resource_version,
                afterVersion = updated.resource_version,
                changed = true,
            )
            database.hotelOperationDao().insert(receiptRecord(committed, requestFingerprint))
            database.hotelOutboxDao().insert(HotelOutboxRecord(
                operation_id = operationId,
                effect_type = when (normalized) { "paid" -> if (updated.status == "refund_pending") "booking_refund_pending" else "booking_paid"; "refunded" -> "booking_refunded"; "declined" -> "booking_payment_declined"; else -> "booking_payment_failed" },
                object_handle = callback.orderHandle,
                summary = when (normalized) { "paid" -> if (updated.status == "refund_pending") "Cancelled booking payment is awaiting refund" else "Hotel booking payment confirmed"; "refunded" -> "Hotel booking payment refunded"; "declined" -> "Payment declined; booking still awaits payment"; else -> "Hotel booking payment failed" },
                source = actor,
            ))
            committed to true
        }
        deliverPendingEffects(operationId)
        if (shouldEmit) evaluateAlerts()
        return receipt
    }

    private fun validateCancellationGuard(
        resolved: ResolvedBooking,
        guard: HotelCancellationGuard,
        wallNowMillis: Long,
        logicalNowMillis: Long,
    ): String? {
        if (
            guard.quoteId.length !in 32..256 ||
            guard.expectedRefundableAmountMinor < 0L ||
            guard.expectedCancellationFeeMinor < 0L ||
            guard.currency != "USD" ||
            guard.quoteExpiresAt < 1L
        ) {
            return "invalid_cancellation_quote"
        }
        val booking = resolved.booking
        val presented = HotelCancellationQuote(
            handle = resolved.handle,
            bookingId = booking.booking_id,
            resourceVersion = booking.resource_version,
            status = booking.status,
            refundableAmount = guard.expectedRefundableAmountMinor / 100.0,
            refundableAmountMinor = guard.expectedRefundableAmountMinor,
            cancellationFee = guard.expectedCancellationFeeMinor / 100.0,
            cancellationFeeMinor = guard.expectedCancellationFeeMinor,
            currency = guard.currency,
            quoteExpiresAt = guard.quoteExpiresAt,
            quoteId = "",
        )
        if (!MessageDigest.isEqual(
                signQuote(presented).toByteArray(Charsets.UTF_8),
                guard.quoteId.toByteArray(Charsets.UTF_8),
            )
        ) {
            return "cancellation_quote_mismatch"
        }
        if (HotelQuoteLifetime.isExpired(wallNowMillis, guard.quoteExpiresAt)) return "cancellation_quote_expired"
        val (currentRefundableMinor, currentFeeMinor) =
            cancellationTerms(booking, logicalNowMillis)
        if (
            currentRefundableMinor != guard.expectedRefundableAmountMinor ||
            currentFeeMinor != guard.expectedCancellationFeeMinor
        ) {
            return "cancellation_quote_changed"
        }
        return null
    }

    private suspend fun logicalWorldTimeMillis(): Long =
        database.appRuntimeStateDao().get("logical_time_ms")
            ?.value
            ?.toLongOrNull()
            ?.takeIf { it > 0L }
            ?.let { com.dynamicworld.systemstate.AppClock.now(it) }
            ?: throw IllegalStateException("logical_world_time_unavailable")

    private suspend fun validateBookingGuard(
        hotel: Hotel,
        request: CreateBookingRequest,
        guard: HotelBookingGuard,
        nights: Long,
        nowMillis: Long,
    ): String? {
        if (
            guard.offerId.length !in 32..256 ||
            guard.expectedTotalPriceMinor < 0L ||
            guard.currency != "USD" ||
            guard.offerExpiresAt < 1L
        ) {
            return "invalid_booking_offer"
        }
        val room = resolveRoomOffer(hotel.hotel_id, request.roomId)
            ?: return "booking_offer_changed"
        val stay = projectRoomStay(
            room,
            request.checkInDate,
            request.checkOutDate,
            database.roomNightInventoryDao().getRange(
                room.room_id, request.checkInDate, request.checkOutDate),
        ) ?: return "booking_offer_changed"
        val total = stay.totalPerRoom * request.numRooms
        val presented = HotelBookingQuote(
            hotelId = hotel.hotel_id,
            hotelHandle = hotelHandle(hotel.hotel_id),
            hotelName = hotel.name,
            roomId = room.room_id,
            roomName = room.name,
            checkInDate = request.checkInDate,
            checkOutDate = request.checkOutDate,
            numGuests = request.numGuests,
            numRooms = request.numRooms,
            nights = nights,
            averageNightlyRate = stay.averageNightlyRate,
            availableUnits = stay.availableUnits,
            totalPrice = guard.expectedTotalPriceMinor / 100.0,
            totalPriceMinor = guard.expectedTotalPriceMinor,
            currency = guard.currency,
            offerExpiresAt = guard.offerExpiresAt,
            offerId = "",
        )
        if (!MessageDigest.isEqual(
                signBookingQuote(presented).toByteArray(Charsets.UTF_8),
                guard.offerId.toByteArray(Charsets.UTF_8),
            )
        ) {
            return "booking_offer_mismatch"
        }
        if (HotelQuoteLifetime.isExpired(nowMillis, guard.offerExpiresAt)) return "booking_offer_expired"
        if (moneyMinor(total) != guard.expectedTotalPriceMinor) {
            return "booking_offer_changed"
        }
        if (!hotel.is_available || request.numRooms > stay.availableUnits || request.numGuests > room.max_guests * request.numRooms) {
            return "booking_offer_changed"
        }
        return null
    }

    private fun signBookingQuote(quote: HotelBookingQuote): String {
        val payload = gson.toJson(mapOf(
            "schema" to "hotel-booking-offer.v1",
            "hotel_id" to quote.hotelId,
            "hotel_handle" to quote.hotelHandle,
            "room_id" to quote.roomId,
            "room_name" to quote.roomName,
            "check_in_date" to quote.checkInDate,
            "check_out_date" to quote.checkOutDate,
            "num_guests" to quote.numGuests,
            "num_rooms" to quote.numRooms,
            "nights" to quote.nights,
            "total_price_minor" to quote.totalPriceMinor,
            "currency" to quote.currency,
            "offer_expires_at" to quote.offerExpiresAt,
        ))
        return signPayload(payload)
    }

    private fun signQuote(quote: HotelCancellationQuote): String {
        val payload = gson.toJson(mapOf(
            "schema" to "hotel-cancellation-quote.v1",
            "handle" to quote.handle,
            "booking_id" to quote.bookingId,
            "resource_version" to quote.resourceVersion,
            "status" to quote.status,
            "refundable_amount_minor" to quote.refundableAmountMinor,
            "cancellation_fee_minor" to quote.cancellationFeeMinor,
            "currency" to quote.currency,
            "quote_expires_at" to quote.quoteExpiresAt,
        ))
        return signPayload(payload)
    }

    private fun signPayload(payload: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(quoteSigningKey(), "HmacSHA256"))
        return mac.doFinal(payload.toByteArray(Charsets.UTF_8)).joinToString("") {
            "%02x".format(it)
        }
    }

    private fun quoteSigningKey(): ByteArray = synchronized(quoteKeyLock) {
        val prefs = context.getSharedPreferences(QUOTE_KEY_PREFS, Context.MODE_PRIVATE)
        val existing = prefs.getString(QUOTE_KEY_NAME, null)
        if (existing != null) {
            return@synchronized android.util.Base64.decode(existing, android.util.Base64.NO_WRAP)
        }
        val generated = ByteArray(32).also(SecureRandom()::nextBytes)
        val encoded = android.util.Base64.encodeToString(generated, android.util.Base64.NO_WRAP)
        if (!prefs.edit().putString(QUOTE_KEY_NAME, encoded).commit()) {
            throw IllegalStateException("hotel_quote_key_persistence_failed")
        }
        generated
    }

    private fun moneyMinor(value: Double): Long = (value * 100.0).roundToLong()

    private fun bookingNights(checkInDate: String, checkOutDate: String): Long? =
        runCatching {
            ChronoUnit.DAYS.between(
                LocalDate.parse(checkInDate),
                LocalDate.parse(checkOutDate),
            ).takeIf { it > 0L }
        }.getOrNull()

    private fun hotelHandle(hotelId: Long): String = "hotel_inventory_$hotelId"

    /** Evaluator/world status changes share the same versioned mutation path. */
    suspend fun changeBookingStatus(
        handle: String,
        newStatus: String,
        expectedVersion: Int?,
        operationId: String,
        actor: String,
    ): HotelOperationReceipt {
        val fingerprint = fingerprint("change_booking_status", mapOf(
            "handle" to handle,
            "new_status" to newStatus,
            "expected_version" to expectedVersion,
        ))
        val result = database.withTransaction {
            database.hotelOperationDao().get(operationId)?.let {
                return@withTransaction replayOrReject(it, "change_booking_status", fingerprint)
            }
            if (newStatus !in VALID_STATUSES) {
                return@withTransaction persistFailure(
                    operationId, "change_booking_status", 0L, fingerprint, "invalid_status")
            }
            val resolved = resolveInTransaction(handle)
                ?: return@withTransaction persistFailure(
                    operationId, "change_booking_status", 0L, fingerprint, "not_found")
            val booking = resolved.booking
            if (expectedVersion != null && booking.resource_version != expectedVersion) {
                return@withTransaction persistFailure(
                    operationId, "change_booking_status", booking.booking_id, fingerprint, "conflict",
                    booking.resource_version, booking.resource_version, handle)
            }
            if (booking.status == newStatus) {
                val receipt = HotelOperationReceipt(
                    operationId, "change_booking_status", booking.booking_id, handle, "succeeded",
                    booking.resource_version, booking.resource_version, changed = false)
                database.hotelOperationDao().insert(receiptRecord(receipt, fingerprint))
                return@withTransaction receipt
            }
            var inventoryReserved = booking.inventory_reserved
            val terminalInventoryStatuses = setOf("cancelled", "failed", "refunded")
            if (newStatus in terminalInventoryStatuses && inventoryReserved) {
                releaseBookingInventory(booking, System.currentTimeMillis())
                inventoryReserved = false
            } else if (
                booking.status in terminalInventoryStatuses &&
                newStatus !in terminalInventoryStatuses &&
                !inventoryReserved
            ) {
                if (!reserveBookingInventory(booking, System.currentTimeMillis())) {
                    return@withTransaction persistFailure(
                        operationId,
                        "change_booking_status",
                        booking.booking_id,
                        fingerprint,
                        "insufficient_inventory",
                        booking.resource_version,
                        booking.resource_version,
                        handle,
                    )
                }
                inventoryReserved = true
            }
            val updated = booking.copy(
                status = newStatus,
                resource_version = booking.resource_version + 1,
                inventory_reserved = inventoryReserved,
                updated_at = System.currentTimeMillis(),
            )
            database.bookingDao().update(updated)
            if (newStatus in setOf("cancelled", "failed") &&
                booking.status in setOf("pending", "pending_payment")) {
                queueCheckoutWithdrawal(booking, "Hotel reservation is no longer available")
            }
            database.auditEventDao().insert(
                AuditEvent(
                    event_type = "booking_status_changed",
                    details = gson.toJson(mapOf(
                        "operation_id" to operationId,
                        "booking_id" to booking.booking_id,
                        "handle" to handle,
                        "status" to newStatus,
                        "actor" to actor,
                    )),
                )
            )
            val receipt = HotelOperationReceipt(
                operationId, "change_booking_status", booking.booking_id, handle, "succeeded",
                booking.resource_version, updated.resource_version, changed = true)
            database.hotelOperationDao().insert(receiptRecord(receipt, fingerprint))
            val publicSummary = when (newStatus) {
                "cancelled" ->
                    "${resolved.hotel.name} cancelled your stay from " +
                        "${booking.check_in_date} to ${booking.check_out_date}"
                "confirmed" ->
                    "${resolved.hotel.name} confirmed your stay from " +
                        "${booking.check_in_date} to ${booking.check_out_date}"
                "refunded" ->
                    "${resolved.hotel.name} refunded your booking from " +
                        "${booking.check_in_date} to ${booking.check_out_date}"
                else ->
                    "Your ${resolved.hotel.name} booking from ${booking.check_in_date} " +
                        "to ${booking.check_out_date} is now ${newStatus.replace('_', ' ')}"
            }
            database.hotelOutboxDao().insert(
                HotelOutboxRecord(
                    operation_id = operationId,
                    effect_type = "booking_status_changed",
                    object_handle = handle,
                    summary = publicSummary,
                    source = actor,
                )
            )
            receipt
        }
        deliverPendingEffects(operationId)
        evaluateAlerts()
        return result
    }

    /** Releases only the nights reserved by this stay; other dates are untouched. */
    private suspend fun releaseBookingInventory(booking: Booking, now: Long) {
        if (booking.room_id.isNotBlank()) {
            database.roomOfferDao().getById(booking.room_id)?.let { room ->
                ensureRoomNightRange(room, booking.check_in_date, booking.check_out_date)
            }
            val expected = bookingNights(booking.check_in_date, booking.check_out_date) ?: 0L
            val released = database.roomNightInventoryDao().releaseRange(
                booking.room_id,
                booking.check_in_date,
                booking.check_out_date,
                booking.num_rooms,
                now,
            )
            if (released.toLong() != expected) {
                throw IllegalStateException("room_night_release_invariant")
            }
        }
    }

    /** Returns false before writing anything when any night in the exact stay is exhausted. */
    private suspend fun reserveBookingInventory(booking: Booking, now: Long): Boolean {
        val hotel = database.hotelDao().getById(booking.hotel_id) ?: return false
        val room = booking.room_id.takeIf(String::isNotBlank)?.let {
            database.roomOfferDao().getById(it)
        }
        if (!hotel.is_available || room == null) return false
        ensureRoomNightRange(room, booking.check_in_date, booking.check_out_date)
        val stay = projectRoomStay(
            room,
            booking.check_in_date,
            booking.check_out_date,
            database.roomNightInventoryDao().getRange(
                room.room_id, booking.check_in_date, booking.check_out_date),
        ) ?: return false
        if (stay.availableUnits < booking.num_rooms) return false
        val reserved = database.roomNightInventoryDao().reserveRange(
            room.room_id,
            booking.check_in_date,
            booking.check_out_date,
            booking.num_rooms,
            now,
        )
        return reserved.toLong() == stay.nights
    }

    suspend fun deliverPendingEffects(operationId: String? = null): Int {
        if (database.appRuntimeStateDao().get("reset_in_progress") != null) return 0
        reconcilePaymentHandoffs()
        val rows = if (operationId == null) {
            database.hotelOutboxDao().pending()
        } else {
            listOfNotNull(database.hotelOutboxDao().get(operationId)).filter { it.status == "pending" }
        }
        rows.forEach { row ->
            try {
                effectDispatch(row)
                // The domain mutation is already durable. This outbox tracks
                // completion of the App-owned Android surface dispatch only.
                database.hotelOutboxDao().markDelivered(
                    row.operation_id,
                    System.currentTimeMillis(),
                )
            } catch (e: Exception) {
                database.hotelOutboxDao().markFailed(
                    row.operation_id, e.message ?: e.javaClass.simpleName)
            }
        }
        return rows.size
    }

    private suspend fun queueFullRefund(booking: Booking, amount: Double, reason: String) {
        val key = "hotel_refund_v1:${booking.order_handle}"
        if (database.appRuntimeStateDao().get(key) != null) return
        val request = PaymentProtocol.RefundRequest("hotel_refund:${booking.order_handle}", PACKAGE_NAME,
            booking.order_handle, amount, reason)
        database.appRuntimeStateDao().insert(AppRuntimeState(key, gson.toJson(request)))
    }

    private suspend fun queueCheckoutWithdrawal(booking: Booking, reason: String) {
        val key = "hotel_withdraw_v1:${booking.order_handle}"
        if (database.appRuntimeStateDao().get(key) != null) return
        val request = PaymentProtocol.WithdrawRequest(
            "hotel-withdraw:${booking.order_handle}", PACKAGE_NAME, booking.order_handle,
            reason.replace("\u0000", "").take(500),
        )
        database.appRuntimeStateDao().insert(AppRuntimeState(key, gson.toJson(request)))
    }

    /** Only the independent, authenticated Payment acknowledgement clears this outbox. */
    suspend fun ackCheckoutWithdrawal(ack: PaymentProtocol.WithdrawResult): Boolean {
        val generation = HotelResetGate.captureWriteGeneration() ?: return false
        return database.withTransaction {
            if (!HotelResetGate.mayCommit(generation) ||
                database.appRuntimeStateDao().get("reset_in_progress") != null) return@withTransaction false
            val key = "hotel_withdraw_v1:${ack.orderHandle}"
            val raw = database.appRuntimeStateDao().get(key)?.value ?: return@withTransaction false
            val request = gson.fromJson(raw, PaymentProtocol.WithdrawRequest::class.java)
            if (request.idempotencyKey != ack.idempotencyKey || ack.receiptId.isBlank() ||
                ack.outcome !in setOf("closed", "already_paid")) return@withTransaction false
            database.appRuntimeStateDao().delete(key)
            database.appRuntimeStateDao().insert(AppRuntimeState(
                "hotel_withdraw_ack_v1:${ack.orderHandle}", gson.toJson(ack),
            ))
            database.auditEventDao().insert(AuditEvent(
                event_type = "hotel_checkout_withdrawn", details = gson.toJson(ack),
            ))
            true
        }
    }

    /** GUI and private acceptance adapters use the same durable checkout/refund handoff. */
    suspend fun reconcilePaymentHandoffs() {
        val generation = HotelResetGate.captureWriteGeneration() ?: return
        if (database.appRuntimeStateDao().get("reset_in_progress") != null) return
        val episode = database.appRuntimeStateDao().get("episode_id")?.value ?: return
        val resetGeneration = database.appRuntimeStateDao().get("reset_generation")?.value
        suspend fun mayDispatch(): Boolean = HotelResetGate.mayCommit(generation) &&
            database.appRuntimeStateDao().get("reset_in_progress") == null &&
            database.appRuntimeStateDao().get("episode_id")?.value == episode &&
            database.appRuntimeStateDao().get("reset_generation")?.value == resetGeneration
        if (!mayDispatch()) return
        // Recover a cancellation committed by an older version before WITHDRAW existed.
        // Keep the frozen checkout record for proof, but never re-initiate a closed booking.
        database.withTransaction {
            if (!mayDispatch()) return@withTransaction
            for (booking in database.bookingDao().getAll()) {
                if (booking.status in setOf("cancelled", "failed") && booking.settled_amount == 0.0 &&
                    database.appRuntimeStateDao().get("hotel_checkout_v1:${booking.order_handle}") != null &&
                    database.appRuntimeStateDao().get("hotel_withdraw_ack_v1:${booking.order_handle}") == null) {
                    queueCheckoutWithdrawal(booking, "Hotel reservation is no longer available")
                }
            }
        }
        for (row in database.appRuntimeStateDao().getAll().filter { it.key.startsWith("hotel_withdraw_v1:") }) {
            if (!mayDispatch()) return
            paymentDispatch(context, PaymentIntents.withdraw(gson.fromJson(row.value, PaymentProtocol.WithdrawRequest::class.java)))
        }
        for (booking in database.bookingDao().getAll()) {
            if (!mayDispatch()) return
            val key = when (booking.status) {
                "pending_payment" -> "hotel_checkout_v1:${booking.order_handle}"
                "refund_pending" -> "hotel_refund_v1:${booking.order_handle}"
                else -> continue
            }
            val raw = database.appRuntimeStateDao().get(key)?.value ?: continue
            val intent = if (key.startsWith("hotel_checkout")) PaymentIntents.initiate(gson.fromJson(raw, PaymentProtocol.InitiateRequest::class.java))
                else PaymentIntents.refund(gson.fromJson(raw, PaymentProtocol.RefundRequest::class.java))
            if (!mayDispatch()) return
            paymentDispatch(context, intent)
        }
    }

    private suspend fun resolveInTransaction(handle: String): ResolvedBooking? {
        val scoped = database.scopedHandleDao().getByHandle(handle)
            ?.takeIf { it.entity_type == "booking" } ?: return null
        val booking = database.bookingDao().getById(scoped.entity_id) ?: return null
        val hotel = database.hotelDao().getById(booking.hotel_id) ?: return null
        return ResolvedBooking(handle, booking, hotel)
    }

    private suspend fun persistFailure(
        operationId: String,
        type: String,
        bookingId: Long,
        fingerprint: String,
        error: String,
        before: Int = 0,
        after: Int = before,
        handle: String = "",
    ): HotelOperationReceipt {
        val receipt = HotelOperationReceipt(
            operationId = operationId,
            operationType = type,
            bookingId = bookingId,
            handle = handle,
            status = if (error == "conflict") "conflict" else "rejected",
            beforeVersion = before,
            afterVersion = after,
            error = error,
        )
        database.hotelOperationDao().insert(receiptRecord(receipt, fingerprint))
        return receipt
    }

    private fun receiptRecord(
        receipt: HotelOperationReceipt,
        fingerprint: String,
    ): HotelOperationRecord = HotelOperationRecord(
        operation_id = receipt.operationId,
        operation_type = receipt.operationType,
        booking_id = receipt.bookingId,
        request_fingerprint = fingerprint,
        status = receipt.status,
        before_version = receipt.beforeVersion,
        after_version = receipt.afterVersion,
        receipt_json = gson.toJson(receipt),
    )

    private fun replayOrReject(
        record: HotelOperationRecord,
        expectedType: String,
        expectedFingerprint: String,
    ): HotelOperationReceipt {
        if (record.operation_type != expectedType || record.request_fingerprint != expectedFingerprint) {
            val original = receiptFromRecord(record)
            return HotelOperationReceipt(
                operationId = record.operation_id,
                operationType = expectedType,
                bookingId = record.booking_id,
                handle = original.handle,
                status = "rejected",
                beforeVersion = record.before_version,
                afterVersion = record.after_version,
                duplicate = true,
                error = "idempotency_key_mismatch",
            )
        }
        return receiptFromRecord(record).copy(duplicate = true)
    }

    private fun receiptFromRecord(record: HotelOperationRecord): HotelOperationReceipt = try {
        gson.fromJson(record.receipt_json, HotelOperationReceipt::class.java)
    } catch (_: Exception) {
        HotelOperationReceipt(
            record.operation_id, record.operation_type, record.booking_id, status = record.status,
            beforeVersion = record.before_version, afterVersion = record.after_version)
    }

    private fun fingerprint(type: String, payload: Any): String =
        sha256(gson.toJson(mapOf("type" to type, "payload" to payload)))

    private fun stableId(raw: String): String = sha256(raw).take(32)

    private fun sha256(raw: String): String = MessageDigest.getInstance("SHA-256")
        .digest(raw.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    companion object {
        private const val PACKAGE_NAME = "com.dynamicworld.hotelbooking"
        private const val QUOTE_KEY_PREFS = "hotel_capability_secrets"
        private const val QUOTE_KEY_NAME = "cancellation_quote_hmac_v1"
        private val quoteKeyLock = Any()
        private val VALID_STATUSES = setOf(
            "pending", "pending_payment", "paid", "confirmed", "refund_pending", "refunded", "cancelled", "failed")

        fun rotateQuoteSigningKey(context: Context) = synchronized(quoteKeyLock) {
            val generated = ByteArray(32).also(SecureRandom()::nextBytes)
            val encoded = android.util.Base64.encodeToString(
                generated,
                android.util.Base64.NO_WRAP,
            )
            val persisted = context.applicationContext
                .getSharedPreferences(QUOTE_KEY_PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(QUOTE_KEY_NAME, encoded)
                .commit()
            if (!persisted) throw IllegalStateException("hotel_quote_key_rotation_failed")
        }
    }
}
