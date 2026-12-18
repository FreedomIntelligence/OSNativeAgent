package com.dynamicworld.ticketbooking.domain

import android.content.Context
import androidx.room.withTransaction
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import com.dynamicworld.dynamicworld.OsWakeScheduler
import com.dynamicworld.dynamicworld.WorldEventTransport
import com.dynamicworld.ticketbooking.EffectEmitter
import com.dynamicworld.ticketbooking.database.TicketDatabase
import com.dynamicworld.ticketbooking.database.entities.AppRuntimeState
import com.dynamicworld.ticketbooking.database.entities.AuditEvent
import com.dynamicworld.ticketbooking.database.entities.DisruptionCase
import com.dynamicworld.ticketbooking.database.entities.ScopedHandle
import com.dynamicworld.ticketbooking.database.entities.TicketOrder
import com.dynamicworld.ticketbooking.database.entities.OrderTraveler
import com.dynamicworld.ticketbooking.database.entities.Trip
import com.dynamicworld.ticketbooking.database.entities.TravelerProfile
import com.dynamicworld.paymentprotocol.PaymentIntents
import com.dynamicworld.paymentprotocol.PaymentProtocol
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

data class TicketSearchSpec(
    val mode: String = "",
    val origin: String = "",
    val destination: String = "",
    val maxPrice: Double = 0.0,
    val cabinClass: String = "",
    val directOnly: Boolean = false,
    val dateStartMs: Long = 0L,
    val dateEndMs: Long = 0L,
    val sort: String = "price",
)

data class TicketSearchSnapshot(
    val mode: String,
    val origin: String,
    val destination: String,
    val dateStartMs: Long,
    val dateEndMs: Long,
    val travelerCount: Int,
    val cabinClass: String,
    val searchedAt: Long,
) {
    fun toSpec(): TicketSearchSpec = TicketSearchSpec(
        mode = mode,
        origin = origin,
        destination = destination,
        dateStartMs = dateStartMs,
        dateEndMs = dateEndMs,
        cabinClass = cabinClass,
    )
}

data class TicketWorldEvent(
    @SerializedName("event_id") val eventId: String = "",
    @SerializedName("event_type") val eventType: String = "trip_updated",
    @SerializedName("trip_id") val tripId: String = "",
    @SerializedName("status") val status: String? = null,
    @SerializedName("delay_min") val delayMinutes: Int? = null,
    @SerializedName("terminal") val terminal: String? = null,
    @SerializedName("arrival_terminal") val arrivalTerminal: String? = null,
    @SerializedName("seats_left") val seatsLeft: Int? = null,
    @SerializedName("price") val price: Double? = null,
    @SerializedName("depart_ts") val departAt: Long? = null,
    @SerializedName("arrive_ts") val arriveAt: Long? = null,
    @SerializedName("reason") val reason: String? = null,
    @SerializedName("occurred_at") val occurredAt: Long = 0L,
)

data class TicketMutationResult(
    val accepted: Boolean,
    val changed: Boolean = false,
    val duplicate: Boolean = false,
    val error: String = "",
    val trip: Trip? = null,
    val order: TicketOrder? = null,
)

data class TicketTravelerSpec(
    val profileId: String = "",
    val name: String,
    val documentType: String,
    val seatPreference: String = "no_preference",
    val baggageSelection: String = "cabin_bag",
    val loyaltyLabel: String = "",
    val documentNumber: String = "",
) {
    val documentLast4: String get() = TravelDocumentPolicy.last4(documentNumber)
}

/**
 * The single mutation boundary for TicketBooking.
 *
 * Compose, the compatibility receiver, evaluator world sync, and Android alarm
 * callbacks all enter here. The evaluator can inject a carrier fact, but it
 * cannot write Room directly or bypass the same transition rules used by UI.
 */
class TicketDomainService(
    private val context: Context,
    private val database: TicketDatabase,
    private val priceAlerts: com.dynamicworld.pricealerts.PriceAlerts = com.dynamicworld.pricealerts.PriceAlerts(context, TicketAlertSource(context, database)),
    private val paymentDispatch: (Context, android.content.Intent) -> Boolean = PaymentIntents::send,
) {
    private val gson = Gson()

    /** GUI and AppFunctions use the same idempotent subscription mutation. */
    suspend fun setFlightWatch(tripId: String, date: String, enabled: Boolean, expectedGeneration: String? = null): Boolean {
        require(tripId.isNotBlank()) { "trip_id is required" }
        val parsedDate = requireNotNull(runCatching { java.time.LocalDate.parse(date) }.getOrNull()) { "date must be YYYY-MM-DD" }
        val generation = captureWriteGeneration(expectedGeneration)
            ?: throw IllegalStateException("reset_in_progress")
        return database.withTransaction {
            check(mayCommitWrite(generation)) { "stale_write_generation" }
            val existing = database.flightWatchDao().get(tripId)
            if (!enabled && existing == null) return@withTransaction false
            if (!enabled && existing != null) {
                require(existing.flight_date == parsedDate.toString() ||
                    database.tripDao().getById(tripId)?.let { flightDate(it) == date } == true) { "flight date does not match" }
                database.flightWatchDao().delete(tripId) > 0
            } else {
                val trip = requireNotNull(database.tripDao().getById(tripId)) { "flight not found" }
                require(trip.mode == "flight" && flightDate(trip) == parsedDate.toString()) { "flight date does not match" }
                if (enabled) database.flightWatchDao().insert(
                    com.dynamicworld.ticketbooking.database.entities.FlightWatch(trip.trip_id, date, nextOperationTime())
                ) != -1L else false
            }
        }
    }

    fun flightDate(trip: Trip): String = java.time.Instant.ofEpochMilli(trip.depart_ts)
        .atZone(java.time.ZoneId.systemDefault()).toLocalDate().toString()

    fun shouldNotifyJourney(trip: Trip): Boolean =
        database.ticketOrderDao().getByTripId(trip.trip_id).any { it.status == "paid" } ||
            (trip.mode == "flight" && database.flightWatchDao().get(trip.trip_id) != null)

    fun search(spec: TicketSearchSpec): List<Trip> = database.tripDao().search(
        spec.mode,
        spec.origin,
        spec.destination,
        spec.maxPrice,
        spec.cabinClass,
        if (spec.directOnly) 1 else 0,
        spec.dateStartMs,
        spec.dateEndMs,
        spec.sort,
    )

    suspend fun recordSearch(
        spec: TicketSearchSpec,
        travelerCount: Int = 1,
        expectedWriteGeneration: String? = null,
    ): TicketSearchSnapshot? {
        val writeGeneration = captureWriteGeneration(expectedWriteGeneration) ?: return null
        return database.withTransaction {
            if (!mayCommitWrite(writeGeneration)) return@withTransaction null
            val now = nextOperationTime()
            val snapshot = TicketSearchSnapshot(
                mode = spec.mode,
                origin = spec.origin,
                destination = spec.destination,
                dateStartMs = spec.dateStartMs,
                dateEndMs = spec.dateEndMs,
                travelerCount = travelerCount.coerceIn(1, 6),
                cabinClass = spec.cabinClass,
                searchedAt = now,
            )
            if (isRestorableSearch(snapshot)) {
                database.appRuntimeStateDao().insert(
                    AppRuntimeState(LAST_SEARCH_STATE_KEY, gson.toJson(snapshot))
                )
            }
            database.auditEventDao().insert(
                AuditEvent(
                    event_type = "tickets_searched",
                    details = gson.toJson(spec),
                    timestamp = now,
                )
            )
            snapshot
        }
    }

    fun restoreSearch(encoded: String?): TicketSearchSnapshot? {
        if (encoded.isNullOrBlank()) return null
        val snapshot = runCatching {
            gson.fromJson(encoded, TicketSearchSnapshot::class.java)
        }.getOrNull() ?: return null
        return snapshot.takeIf(::isRestorableSearch)
    }

    private fun isRestorableSearch(snapshot: TicketSearchSnapshot): Boolean =
        snapshot.mode in setOf("flight", "train") &&
            snapshot.origin.isNotBlank() &&
            snapshot.destination.isNotBlank() &&
            snapshot.origin != snapshot.destination &&
            snapshot.dateStartMs > 0L &&
            snapshot.dateEndMs > snapshot.dateStartMs &&
            snapshot.travelerCount in 1..6

    suspend fun reset(
        taskId: String,
        episodeId: String,
        trips: List<Trip>,
        orders: List<TicketOrder>,
        resetAt: Long,
    ) = resetMutex.withLock {
        priceAlerts.reset()
        val previousToken = canonicalGenerationToken().orEmpty()
        val previousGeneration = database.appRuntimeStateDao().get(RESET_GENERATION_KEY)
            ?.value?.toLongOrNull() ?: 0L
        val resetGeneration = maxOf(previousGeneration + 1L, System.currentTimeMillis()).toString()
        TicketResetGate.beginReset(resetGeneration)
        try {
            database.appRuntimeStateDao().insert(AppRuntimeState(RESET_IN_PROGRESS_KEY, resetGeneration))
            database.withTransaction {
                database.tripDao().deleteAll()
                database.ticketOrderDao().deleteAll()
                database.scopedHandleDao().deleteAll()
                database.auditEventDao().deleteAll()
                database.appRuntimeStateDao().deleteAll()
                database.appRuntimeStateDao().insert(AppRuntimeState(RESET_IN_PROGRESS_KEY, resetGeneration))
                database.travelerProfileDao().deleteAll()
                database.orderTravelerDao().deleteAll()
                database.disruptionCaseDao().deleteAll()
                database.flightWatchDao().deleteAll()
                database.appRuntimeStateDao().insert(AppRuntimeState("task_id", taskId))
                database.appRuntimeStateDao().insert(AppRuntimeState("episode_id", episodeId))
                database.appRuntimeStateDao().insert(
                    AppRuntimeState("last_sync_at", resetAt.toString())
                )
                database.appRuntimeStateDao().insert(
                    AppRuntimeState("logical_time_ms", resetAt.toString())
                )
                database.appRuntimeStateDao().insert(
                    AppRuntimeState("operation_clock_ms", resetAt.toString())
                )
                trips.forEach(database.tripDao()::insert)
                orders.forEach { order ->
                    database.ticketOrderDao().insert(order)
                    database.orderTravelerDao().insertAll(
                        listOf(
                            OrderTraveler(
                                traveler_snapshot_id = "traveler_snapshot_${order.order_id}_1",
                                order_id = order.order_id,
                                position = 1,
                                name = order.passenger.ifBlank { "Guest" },
                                document_type = order.document_type,
                                document_last4 = order.document_last4,
                                seat_preference = order.seat_preference,
                                baggage_selection = order.baggage_selection,
                                created_at = order.created_at,
                                document_number = order.document_number,
                            )
                        )
                    )
                    database.scopedHandleDao().insert(
                        ScopedHandle(order.order_handle, "ticket_order", 0, resetAt)
                    )
                    val seededTrip = trips.firstOrNull { it.trip_id == order.trip_id }
                    if (seededTrip?.service_status == TicketWorldPolicy.STATUS_CANCELLED && order.status !in setOf("cancelled", "refunded")) {
                        database.disruptionCaseDao().insert(
                            DisruptionCase(
                                case_id = "disruption_${order.order_id}_${seededTrip.resource_version}",
                                order_id = order.order_id,
                                original_trip_id = seededTrip.trip_id,
                                reason = seededTrip.status_reason.ifBlank { "Carrier cancelled this journey" },
                                original_resource_version = seededTrip.resource_version,
                                opened_at = seededTrip.last_updated_at,
                                updated_at = seededTrip.last_updated_at,
                            )
                        )
                    }
                }
                database.appRuntimeStateDao().insert(AppRuntimeState(RESET_GENERATION_KEY, resetGeneration))
            }
            TicketResetGate.completeReset(resetGeneration)
            database.appRuntimeStateDao().delete(RESET_IN_PROGRESS_KEY)
        } catch (error: Throwable) {
            TicketResetGate.abortReset(previousToken)
            // Preserve the durable fence on failure. The previous episode may
            // already have been partially cleared, so exposing either old or
            // new rows would be less safe than failing closed until the next
            // successful RESET replaces and releases this fence.
            throw error
        }
        reconcileTime(
            now = resetAt,
            emitNotifications = false,
            expectedWriteGeneration = resetGeneration,
        )
    }

    suspend fun book(
        tripId: String,
        passenger: String = "",
        seatPreference: String = "no_preference",
        actor: String,
        documentType: String = "not_provided",
        contactEmail: String = "",
        baggageSelection: String = "cabin_bag",
        policyAcknowledged: Boolean = true,
        quoteResourceVersion: Int? = null,
        travelers: List<TicketTravelerSpec> = emptyList(),
        expectedWriteGeneration: String? = null,
        fareId: String = "",
        insuranceId: String = "none",
        quoteToken: String = "",
        requestId: String = "",
        documentNumber: String = "",
    ): TicketMutationResult {
        val writeGeneration = captureWriteGeneration(expectedWriteGeneration)
            ?: return TicketMutationResult(false, error = "reset_in_progress")
        val requestedTravelers = travelers.ifEmpty {
            listOf(
                TicketTravelerSpec(
                    name = passenger,
                    documentType = documentType,
                    documentNumber = documentNumber,
                    seatPreference = seatPreference,
                    baggageSelection = baggageSelection,
                )
            )
        }
        if (requestedTravelers.size !in 1..6) return TicketMutationResult(false, error = "invalid_traveler_count")
        if (fareId.isNotBlank() && !requestId.matches(Regex("[A-Za-z0-9_-]{1,100}"))) return TicketMutationResult(false, error = "invalid_request_id")
        val result = database.withTransaction {
            if (!mayCommitWrite(writeGeneration)) return@withTransaction TicketMutationResult(false, error = "episode_changed")
            val profiles = database.travelerProfileDao().getAll().associateBy { it.traveler_id }
            val submittedTravelers = requestedTravelers.map { traveler ->
                val profile = profiles[traveler.profileId]
                if (traveler.profileId.isNotBlank() && profile == null) {
                    return@withTransaction TicketMutationResult(false, error = "unknown_traveler_profile")
                }
                val number = TravelDocumentPolicy.normalize(traveler.documentNumber.ifBlank { profile?.document_number.orEmpty() })
                val type = traveler.documentType.ifBlank { profile?.document_type.orEmpty() }
                if (!TravelDocumentPolicy.valid(type, number)) {
                    return@withTransaction TicketMutationResult(false, error = "invalid_document")
                }
                traveler.copy(name = traveler.name.ifBlank { profile?.name.orEmpty() }.trim(), documentType = type,
                    documentNumber = number)
            }
            if (submittedTravelers.any { it.name.isBlank() }) return@withTransaction TicketMutationResult(false, error = "missing_passenger")
            val fingerprint = FlightFarePolicy.hash(gson.toJson(listOf(tripId, submittedTravelers, contactEmail.trim(), policyAcknowledged, fareId, insuranceId, quoteToken)))
            if (requestId.isNotBlank()) database.ticketOrderDao().getByRequestId(requestId)?.let { existing ->
                return@withTransaction if (existing.booking_request_fingerprint == fingerprint)
                    TicketMutationResult(true, duplicate = true, order = existing)
                else TicketMutationResult(false, error = "request_id_conflict")
            }
            val trip = database.tripDao().getById(tripId)
                ?: return@withTransaction TicketMutationResult(false, error = "trip_not_found")
            if (trip.service_status in setOf(
                    TicketWorldPolicy.STATUS_CANCELLED,
                    TicketWorldPolicy.STATUS_DEPARTED,
                    TicketWorldPolicy.STATUS_ARRIVED,
                )
            ) {
                return@withTransaction TicketMutationResult(false, error = "trip_not_bookable", trip = trip)
            }
            if (trip.seats_left < submittedTravelers.size) {
                return@withTransaction TicketMutationResult(false, error = "sold_out", trip = trip)
            }
            if (quoteResourceVersion != null && quoteResourceVersion != trip.resource_version) {
                return@withTransaction TicketMutationResult(false, error = "quote_changed", trip = trip)
            }
            if (TicketWorldPolicy.effectiveDepartAt(trip.depart_ts, trip.delay_min) <= (currentLogicalTime() ?: Long.MAX_VALUE)) {
                return@withTransaction TicketMutationResult(false, error = "trip_not_bookable", trip = trip)
            }
            val quote = if (fareId.isBlank()) null else try {
                FlightFarePolicy.quote(trip, fareId, submittedTravelers.map { it.baggageSelection }, insuranceId)
            } catch (failure: IllegalArgumentException) {
                return@withTransaction TicketMutationResult(false, error = failure.message ?: "invalid_selection", trip = trip)
            }
            if (quote != null && (quoteToken.isBlank() || quoteToken != quote.token)) {
                return@withTransaction TicketMutationResult(false, error = "quote_changed", trip = trip)
            }
            if (actor == "gui" || quote != null) {
                if (submittedTravelers.any { it.documentType !in setOf("passport", "national_id") }) {
                    return@withTransaction TicketMutationResult(false, error = "missing_document", trip = trip)
                }
                if (!contactEmail.matches(Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$"))) {
                    return@withTransaction TicketMutationResult(false, error = "invalid_contact", trip = trip)
                }
                if (!policyAcknowledged) {
                    return@withTransaction TicketMutationResult(false, error = "policy_not_acknowledged", trip = trip)
                }
            }
            val now = nextOperationTime()
            val orderId = "ticket_order_${UUID.randomUUID()}"
            val orderHandle = "ticket_$orderId"
            val normalizedTravelers = submittedTravelers.map { traveler ->
                traveler.copy(
                    name = traveler.name.trim(),
                    documentType = traveler.documentType.takeIf { it in setOf("passport", "national_id") } ?: "not_provided",
                    seatPreference = traveler.seatPreference.takeIf { it in setOf("no_preference", "window", "aisle", "quiet") } ?: "no_preference",
                    baggageSelection = traveler.baggageSelection.takeIf { it in setOf("personal_item", "cabin_bag", "checked_bag", "included", "checked_20", "checked_30") } ?: "cabin_bag",
                )
            }
            val order = TicketOrder(
                order_id = orderId,
                trip_id = trip.trip_id,
                mode = trip.mode,
                carrier = trip.carrier,
                origin = trip.origin,
                destination = trip.destination,
                depart_ts = trip.depart_ts,
                cabin_class = trip.cabin_class,
                price = quote?.let { it.totalMinor / 100.0 } ?: trip.price * normalizedTravelers.size,
                unit_price = quote?.let { it.unitFareMinor / 100.0 } ?: trip.price,
                traveler_count = normalizedTravelers.size,
                passenger = normalizedTravelers.joinToString(", ", transform = TicketTravelerSpec::name),
                seat_preference = normalizedTravelers.first().seatPreference,
                document_type = normalizedTravelers.first().documentType,
                document_last4 = normalizedTravelers.first().documentLast4,
                document_number = normalizedTravelers.first().documentNumber,
                contact_email = contactEmail.trim(),
                baggage_selection = normalizedTravelers.first().baggageSelection,
                fare_policy_acknowledged = policyAcknowledged,
                quote_resource_version = trip.resource_version,
                fare_brand_snapshot = quote?.fare?.title ?: trip.fare_brand,
                baggage_policy_snapshot = quote?.fare?.let(FlightFarePolicy::baggageRules) ?: trip.baggage_policy,
                change_policy_snapshot = quote?.fare?.let(FlightFarePolicy::changeRules) ?: trip.change_policy,
                refund_policy_snapshot = quote?.fare?.let(FlightFarePolicy::refundRules) ?: trip.refund_policy,
                fare_quote_json = quote?.let(FlightFarePolicy::json).orEmpty(),
                booking_request_id = requestId,
                booking_request_fingerprint = fingerprint,
                status = "pending_payment",
                order_handle = orderHandle,
                journey_status = TicketWorldPolicy.journeyStatus(trip.service_status),
                created_at = now,
                updated_at = now,
            )
            val checkoutSummary = runCatching {
                ticketCheckoutSummary(order, trip, normalizedTravelers, quote, java.time.ZoneId.systemDefault())
            }.getOrElse {
                return@withTransaction TicketMutationResult(false, error = "invalid_checkout_details", trip = trip)
            }
            database.ticketOrderDao().insert(order)
            database.appRuntimeStateDao().insert(AppRuntimeState(
                com.dynamicworld.paymentprotocol.CheckoutSummary.key(order.order_handle), checkoutSummary,
            ))
            queuePaymentCheckout(order, checkoutSummary)
            database.orderTravelerDao().insertAll(
                normalizedTravelers.mapIndexed { index, traveler ->
                    OrderTraveler(
                        traveler_snapshot_id = "traveler_snapshot_${orderId}_${index + 1}",
                        order_id = orderId,
                        position = index + 1,
                        profile_id = traveler.profileId,
                        name = traveler.name,
                        document_type = traveler.documentType,
                        document_last4 = traveler.documentLast4,
                        document_number = traveler.documentNumber,
                        seat_preference = traveler.seatPreference,
                        baggage_selection = traveler.baggageSelection,
                        loyalty_label = traveler.loyaltyLabel,
                        created_at = now,
                    )
                }
            )
            database.tripDao().update(
                trip.copy(
                    seats_left = trip.seats_left - normalizedTravelers.size,
                    resource_version = trip.resource_version + 1,
                    last_updated_at = now,
                )
            )
            database.scopedHandleDao().insert(
                ScopedHandle(orderHandle, "ticket_order", 0, now)
            )
            database.auditEventDao().insert(
                AuditEvent(
                    event_type = "ticket_booked",
                    details = gson.toJson(
                        mapOf("order_id" to orderId, "trip_id" to tripId, "traveler_count" to normalizedTravelers.size, "actor" to actor)
                    ),
                    timestamp = now,
                )
            )
            TicketMutationResult(true, changed = true, trip = trip, order = order)
        }
        result.order?.takeIf { result.accepted && it.status == "pending_payment" && mayCommitWrite(writeGeneration) }?.let { raisePaymentCheckout(it) }
        result.order?.takeIf { result.changed && mayCommitWrite(writeGeneration) }?.let { order ->
            EffectEmitter.emit(
                context,
                PACKAGE_NAME,
                "ticket_booked",
                order.order_handle,
                "${order.carrier} ticket reserved; payment is pending",
                actor,
                order.created_at,
            )
        }
        if (mayCommitWrite(writeGeneration)) {
            priceAlerts.evaluate()
            scheduleNextWorldWake()
        }
        return result
    }

    suspend fun markPaid(orderId: String, checkoutId: String?, actor: String): TicketMutationResult {
        val writeGeneration = captureWriteGeneration()
            ?: return TicketMutationResult(false, error = "reset_in_progress")
        val result = database.withTransaction {
            if (!mayCommitWrite(writeGeneration)) return@withTransaction TicketMutationResult(false, error = "episode_changed")
            val order = database.ticketOrderDao().getById(orderId)
                ?: return@withTransaction TicketMutationResult(false, error = "order_not_found")
            if (order.status == "cancelled") {
                return@withTransaction TicketMutationResult(false, error = "order_cancelled", order = order)
            }
            if (order.status == "paid") {
                return@withTransaction TicketMutationResult(true, duplicate = true, order = order)
            }
            val now = nextOperationTime()
            val updated = order.copy(
                status = "paid",
                checkout_id = checkoutId ?: order.checkout_id,
                updated_at = now,
            )
            database.ticketOrderDao().update(updated)
            database.auditEventDao().insert(
                AuditEvent(
                    event_type = "ticket_paid",
                    details = gson.toJson(mapOf("order_id" to orderId, "actor" to actor)),
                    timestamp = now,
                )
            )
            TicketMutationResult(true, changed = true, order = updated)
        }
        result.order?.takeIf { result.changed && mayCommitWrite(writeGeneration) }?.let { order ->
            EffectEmitter.emit(
                context,
                PACKAGE_NAME,
                "ticket_paid",
                order.order_handle,
                "Ticket confirmed for ${order.origin} to ${order.destination}",
                actor,
                order.updated_at,
            )
        }
        return result
    }

    /** Atomically commits a fully authenticated Mosaic Payment result and its proof. */
    suspend fun applyPaymentResult(
        callback: PaymentProtocol.CallbackResult,
        actor: String = "payment_app",
    ): TicketMutationResult {
        val writeGeneration = captureWriteGeneration()
            ?: return TicketMutationResult(false, error = "reset_in_progress")
        val result = database.withTransaction {
            if (!mayCommitWrite(writeGeneration)) {
                return@withTransaction TicketMutationResult(false, error = "episode_changed")
            }
            applyCancellationResult(callback)?.let { return@withTransaction it }
            applyAdjustmentResult(callback)?.let { return@withTransaction it }
            val order = database.ticketOrderDao().getByHandle(callback.orderHandle)
                ?: return@withTransaction TicketMutationResult(false, error = "order_not_found")
            val exactReplay = order.payment_result_idempotency_key == callback.idempotencyKey &&
                order.checkout_id == callback.checkoutId && order.payment_id == callback.paymentId &&
                order.payment_receipt_id == callback.receiptId &&
                order.payment_result_version == callback.version &&
                (callback.status in setOf("declined", "failed") || kotlin.math.abs(order.settled_amount - callback.amount) <= 0.01)
            if (exactReplay) return@withTransaction TicketMutationResult(true, duplicate = true, order = order)
            if (kotlin.math.abs(callback.amount - order.price) > 0.01) {
                return@withTransaction TicketMutationResult(false, error = "amount_mismatch", order = order)
            }
            if (order.checkout_id.isNotBlank() && order.checkout_id != callback.checkoutId) {
                return@withTransaction TicketMutationResult(false, error = "checkout_mismatch", order = order)
            }
            if (callback.version <= order.payment_result_version) {
                return@withTransaction TicketMutationResult(false, error = "stale_payment_result", order = order)
            }
            val payableService = database.tripDao().getById(order.trip_id)?.let(::serviceAcceptsPayment) == true
            val targetStatus = when (callback.status) {
                "paid" -> when (order.status) {
                    "pending_payment" -> if (payableService) "paid" else "refund_pending"
                    "cancelled" -> "refund_pending"
                    else -> null
                }
                "declined" -> if (order.status == "pending_payment") "pending_payment" else null
                "failed" -> if (order.status in setOf("pending_payment", "cancelled")) "cancelled" else null
                "refunded" -> if (order.status in setOf("refund_pending", "cancelled")) "refunded" else null
                else -> null
            } ?: return@withTransaction TicketMutationResult(false, error = "invalid_payment_transition", order = order)
            val now = nextOperationTime()
            if (targetStatus == "cancelled" && order.status == "pending_payment") {
                database.tripDao().getById(order.trip_id)?.let { trip ->
                    if (trip.service_status != TicketWorldPolicy.STATUS_CANCELLED) {
                        database.tripDao().update(trip.copy(
                            seats_left = trip.seats_left + order.traveler_count,
                            resource_version = trip.resource_version + 1,
                            last_updated_at = now,
                        ))
                    }
                }
            }
            val updated = order.copy(
                status = targetStatus,
                checkout_id = callback.checkoutId,
                payment_id = callback.paymentId,
                payment_receipt_id = callback.receiptId,
                payment_result_version = callback.version,
                payment_result_idempotency_key = callback.idempotencyKey,
                settled_amount = if (callback.status in setOf("declined", "failed")) order.settled_amount else callback.amount,
                updated_at = now,
            )
            database.ticketOrderDao().update(updated)
            if (callback.status == "paid") saveSettlementLegs(order.order_id, listOf(TicketSettlementLeg(
                order.order_handle, ticketMinor(callback.amount), checkoutId = callback.checkoutId,
                paymentId = callback.paymentId, callbackVersion = callback.version,
            )))
            if (callback.status == "paid" && targetStatus == "refund_pending") {
                database.appRuntimeStateDao().insert(AppRuntimeState("ticket_cancellation_v1:${order.order_id}",
                    gson.toJson(TicketCancellationSettlement("cancel_${order.order_id}", order.order_id,
                        listOf(TicketRefundLeg(order.order_handle, ticketMinor(callback.amount)))))))
            }
            database.auditEventDao().insert(AuditEvent(
                event_type = "ticket_payment_result",
                details = gson.toJson(mapOf(
                    "order_id" to order.order_id,
                    "order_handle" to callback.orderHandle,
                    "status" to callback.status,
                    "checkout_id" to callback.checkoutId,
                    "payment_id" to callback.paymentId,
                    "amount" to callback.amount,
                    "version" to callback.version,
                    "receipt_id" to callback.receiptId,
                    "idempotency_key" to callback.idempotencyKey,
                    "actor" to actor,
                )),
                timestamp = now,
            ))
            TicketMutationResult(true, changed = true, order = updated)
        }
        result.order?.takeIf { result.changed && mayCommitWrite(writeGeneration) }?.let { order ->
            EffectEmitter.emit(
                context,
                PACKAGE_NAME,
                "ticket_payment_result",
                order.order_handle,
                when {
                    order.status == "paid" && order.journey_status != "disrupted" && callback.status == "paid" -> "Ticket confirmed for ${order.origin} to ${order.destination}"
                    order.status == "refunded" -> "Ticket refund completed"
                    callback.status in setOf("refunded", "partially_refunded") -> "Fare refund recorded; review your journey details"
                    callback.status == "failed" -> "Payment request closed; review your journey details"
                    else -> "Ticket payment was not completed"
                },
                actor,
                order.updated_at,
            )
        }
        if (result.changed && mayCommitWrite(writeGeneration)) {
            reconcilePaymentHandoffs()
            priceAlerts.evaluate()
        }
        return result
    }

    suspend fun cancelOrder(
        orderId: String,
        actor: String,
        expectedWriteGeneration: String? = null,
    ): TicketMutationResult {
        val writeGeneration = captureWriteGeneration(expectedWriteGeneration)
            ?: return TicketMutationResult(false, error = "reset_in_progress")
        val result = database.withTransaction {
            if (!mayCommitWrite(writeGeneration)) return@withTransaction TicketMutationResult(false, error = "episode_changed")
            val committedOrder = database.ticketOrderDao().getById(orderId)
                ?: return@withTransaction TicketMutationResult(false, error = "order_not_found")
            if (committedOrder.status == "rebooking_attention") {
                return@withTransaction TicketMutationResult(false, error = "settlement_needs_review", order = committedOrder)
            }
            val pendingRevision = if (committedOrder.status == "rebooking_pending") {
                database.appRuntimeStateDao().getAll().filter { it.key.startsWith("ticket_rebooking_v1:") }
                    .map { gson.fromJson(it.value, TicketRebookingRevision::class.java) }.firstOrNull { it.orderId == orderId && it.state in setOf("awaiting_payment", "awaiting_refund") }
                    ?: return@withTransaction TicketMutationResult(false, error = "revision_not_found", order = committedOrder)
            } else null
            if (pendingRevision?.state == "awaiting_refund") {
                return@withTransaction TicketMutationResult(false, error = "refund_settlement_in_progress", order = committedOrder)
            }
            // Resolve the settled journey for validation without changing its pending
            // revision. A rejected cancellation is a normal transaction return, so
            // releasing seats or cancelling a revision before these guards would commit.
            val order = pendingRevision?.original ?: committedOrder
            if (order.status in setOf("cancelled", "refund_pending", "refunded")) {
                return@withTransaction TicketMutationResult(true, duplicate = true, order = order)
            }
            val trip = database.tripDao().getById(order.trip_id)
            if (trip?.service_status in setOf(
                    TicketWorldPolicy.STATUS_DEPARTED,
                    TicketWorldPolicy.STATUS_ARRIVED,
                )
            ) {
                return@withTransaction TicketMutationResult(false, error = "journey_started", order = committedOrder)
            }
            val fareQuote = FlightFarePolicy.saved(order.fare_quote_json)
            if (order.status == "paid" && fareQuote?.fare?.refundable == false && trip?.service_status != TicketWorldPolicy.STATUS_CANCELLED && order.journey_status != "disrupted") {
                return@withTransaction TicketMutationResult(false, error = "fare_non_refundable", order = committedOrder)
            }
            val now = nextOperationTime()
            pendingRevision?.let { revision ->
                database.tripDao().getById(revision.replacement.trip_id)?.let { reserved ->
                    database.tripDao().update(reserved.copy(seats_left = reserved.seats_left + revision.original.traveler_count,
                        resource_version = reserved.resource_version + 1, last_updated_at = now))
                }
                saveRevision(revision.copy(state = "cancelled"))
                queueCheckoutWithdrawal(revision.paymentHandle, "Rebooking reservation cancelled")
                database.disruptionCaseDao().getById(revision.caseId)?.let {
                    database.disruptionCaseDao().update(it.copy(status = "declined", updated_at = now))
                }
            }
            val targetStatus = if (order.status == "paid") "refund_pending" else "cancelled"
            val updated = order.copy(status = targetStatus, updated_at = now)
            database.ticketOrderDao().update(updated)
            if (order.status == "pending_payment") queueCheckoutWithdrawal(updated, "Ticket order cancelled")
            if (targetStatus == "refund_pending") {
                val legs = settlementLegs(order)
                val refunds = allocateTicketRefund(legs, legs.sumOf { it.chargedMinor - it.refundedMinor })
                database.appRuntimeStateDao().insert(AppRuntimeState("ticket_cancellation_v1:${order.order_id}",
                    gson.toJson(TicketCancellationSettlement("cancel_${order.order_id}", order.order_id, refunds))))
            }
            if (trip != null && trip.service_status != TicketWorldPolicy.STATUS_CANCELLED) {
                database.tripDao().update(
                    trip.copy(
                        seats_left = trip.seats_left + order.traveler_count,
                        resource_version = trip.resource_version + 1,
                        last_updated_at = now,
                    )
                )
            }
            database.auditEventDao().insert(
                AuditEvent(
                    event_type = "ticket_cancelled",
                    details = gson.toJson(mapOf(
                        "order_id" to orderId,
                        "actor" to actor,
                        "status" to targetStatus,
                    )),
                    timestamp = now,
                )
            )
            TicketMutationResult(true, changed = true, order = updated)
        }
        result.order?.takeIf { result.changed && mayCommitWrite(writeGeneration) }?.let { order ->
            EffectEmitter.emit(
                context,
                PACKAGE_NAME,
                "ticket_cancelled",
                order.order_handle,
                if (order.status == "refund_pending") "Ticket cancelled; refund requested" else "Ticket order cancelled",
                actor,
                order.updated_at,
            )
        }
        if (result.accepted && mayCommitWrite(writeGeneration)) reconcilePaymentHandoffs()
        if (result.changed && mayCommitWrite(writeGeneration)) priceAlerts.evaluate()
        return result
    }

    suspend fun markRefunded(orderId: String, actor: String): TicketMutationResult {
        val writeGeneration = captureWriteGeneration()
            ?: return TicketMutationResult(false, error = "reset_in_progress")
        val result = database.withTransaction {
            if (!mayCommitWrite(writeGeneration)) return@withTransaction TicketMutationResult(false, error = "episode_changed")
            val order = database.ticketOrderDao().getById(orderId)
                ?: return@withTransaction TicketMutationResult(false, error = "order_not_found")
            if (order.status == "refunded") {
                return@withTransaction TicketMutationResult(true, duplicate = true, order = order)
            }
            if (order.status !in setOf("refund_pending", "cancelled")) {
                return@withTransaction TicketMutationResult(false, error = "refund_not_requested", order = order)
            }
            val now = nextOperationTime()
            val updated = order.copy(status = "refunded", updated_at = now)
            database.ticketOrderDao().update(updated)
            database.auditEventDao().insert(
                AuditEvent(
                    event_type = "ticket_refunded",
                    details = gson.toJson(mapOf("order_id" to orderId, "actor" to actor)),
                    timestamp = now,
                )
            )
            TicketMutationResult(true, changed = true, order = updated)
        }
        result.order?.takeIf { result.changed && mayCommitWrite(writeGeneration) }?.let { order ->
            EffectEmitter.emit(
                context,
                PACKAGE_NAME,
                "ticket_refunded",
                order.order_handle,
                "Ticket refund completed",
                actor,
                order.updated_at,
            )
        }
        return result
    }

    suspend fun applyWorldEvent(event: TicketWorldEvent): TicketMutationResult {
        val eventId = event.eventId.trim()
        if (eventId.isBlank()) return TicketMutationResult(false, error = "missing_event_id")
        if (event.tripId.isBlank()) return TicketMutationResult(false, error = "missing_trip_id")
        val writeGeneration = captureWriteGeneration()
            ?: return TicketMutationResult(false, error = "reset_in_progress")
        var journeyChanged = false
        val result = database.withTransaction {
            if (!mayCommitWrite(writeGeneration)) return@withTransaction TicketMutationResult(false, error = "episode_changed")
            val ledgerKey = WorldEventTransport.ledgerKey(eventId)
            if (database.appRuntimeStateDao().get(ledgerKey) != null) {
                return@withTransaction TicketMutationResult(true, duplicate = true)
            }
            val existing = database.tripDao().getById(event.tripId)
                ?: return@withTransaction TicketMutationResult(false, error = "trip_not_found")
            val nextStatus = event.status ?: existing.service_status
            if (!TicketWorldPolicy.canTransition(existing.service_status, nextStatus)) {
                return@withTransaction TicketMutationResult(false, error = "invalid_status_transition", trip = existing)
            }
            if ((event.delayMinutes ?: 0) < 0 || (event.seatsLeft ?: 0) < 0 || (event.price ?: 0.0) < 0.0) {
                return@withTransaction TicketMutationResult(false, error = "invalid_world_values", trip = existing)
            }
            val now = event.occurredAt.takeIf { it > 0L }
                ?: currentLogicalTime()
                ?: return@withTransaction TicketMutationResult(
                    false,
                    error = "logical_time_unavailable",
                    trip = existing,
                )
            val shiftedDeparture = event.departAt ?: existing.depart_ts
            val shiftedArrival = event.arriveAt ?: if (event.departAt != null) {
                existing.arrive_ts + (shiftedDeparture - existing.depart_ts)
            } else {
                existing.arrive_ts
            }
            if (shiftedArrival <= shiftedDeparture) {
                return@withTransaction TicketMutationResult(false, error = "invalid_time_range", trip = existing)
            }
            val updated = existing.copy(
                service_status = nextStatus,
                delay_min = event.delayMinutes ?: existing.delay_min,
                terminal = event.terminal ?: existing.terminal,
                arrival_terminal = event.arrivalTerminal ?: existing.arrival_terminal,
                seats_left = event.seatsLeft ?: existing.seats_left,
                price = event.price ?: existing.price,
                depart_ts = shiftedDeparture,
                arrive_ts = shiftedArrival,
                status_reason = event.reason ?: existing.status_reason,
                resource_version = existing.resource_version + 1,
                last_updated_at = now,
            )
            // A paid traveler needs journey updates, not public fare/seat churn.
            journeyChanged = updated.service_status != existing.service_status ||
                updated.delay_min != existing.delay_min || updated.terminal != existing.terminal ||
                updated.arrival_terminal != existing.arrival_terminal ||
                updated.depart_ts != existing.depart_ts || updated.arrive_ts != existing.arrive_ts ||
                updated.status_reason != existing.status_reason
            database.tripDao().update(updated)
            database.ticketOrderDao().setJourneyStatusForTrip(
                updated.trip_id,
                TicketWorldPolicy.journeyStatus(updated.service_status),
                now,
            )
            cancelUnavailablePendingOrders(updated, now)
            if (updated.service_status == TicketWorldPolicy.STATUS_CANCELLED) {
                database.ticketOrderDao().getByTripId(updated.trip_id)
                    .filter { it.status in setOf("paid", "rebooking_pending") && it.journey_status != TicketWorldPolicy.JOURNEY_COMPLETED }
                    .forEach { order ->
                        if (database.disruptionCaseDao().getLatestForOrder(order.order_id)?.status != "open") {
                            database.disruptionCaseDao().insert(
                                DisruptionCase(
                                    case_id = "disruption_${order.order_id}_${updated.resource_version}",
                                    order_id = order.order_id,
                                    original_trip_id = updated.trip_id,
                                    reason = updated.status_reason.ifBlank { "Carrier cancelled this journey" },
                                    original_resource_version = updated.resource_version,
                                    opened_at = now,
                                    updated_at = now,
                                )
                            )
                        }
                    }
            }
            database.appRuntimeStateDao().insert(AppRuntimeState(ledgerKey, now.toString()))
            database.appRuntimeStateDao().insert(AppRuntimeState("last_sync_at", now.toString()))
            database.appRuntimeStateDao().insert(AppRuntimeState("logical_time_ms", now.toString()))
            advanceOperationClock(now)
            database.auditEventDao().insert(
                AuditEvent(
                    event_type = "world_${event.eventType}",
                    details = gson.toJson(
                        mapOf(
                            "event_id" to eventId,
                            "trip_id" to event.tripId,
                            "before_status" to existing.service_status,
                            "after_status" to updated.service_status,
                            "delay_min" to updated.delay_min,
                            "departure_terminal" to updated.terminal,
                            "arrival_terminal" to updated.arrival_terminal,
                            "reason" to updated.status_reason,
                        )
                    ),
                    timestamp = now,
                )
            )
            TicketMutationResult(true, changed = updated != existing, trip = updated)
        }
        result.trip?.takeIf { journeyChanged && mayCommitWrite(writeGeneration) &&
            shouldNotifyJourney(it)
        }?.let { trip ->
            EffectEmitter.emit(
                context,
                PACKAGE_NAME,
                "trip_updated",
                "trip_${trip.trip_id}",
                worldSummary(trip),
                "carrier_sync",
                trip.last_updated_at,
            )
        }
        if (mayCommitWrite(writeGeneration)) {
            reconcilePaymentHandoffs()
            priceAlerts.evaluate()
            scheduleNextWorldWake()
        }
        return result
    }

    fun replacementTrips(case: DisruptionCase): List<Trip> {
        val original = database.tripDao().getById(case.original_trip_id) ?: return emptyList()
        val requiredSeats = database.ticketOrderDao().getById(case.order_id)?.traveler_count ?: 1
        return database.tripDao().getAll()
            .filter { candidate ->
                candidate.trip_id != original.trip_id &&
                    candidate.mode == original.mode &&
                    candidate.origin == original.origin &&
                    candidate.destination == original.destination &&
                    candidate.service_status == TicketWorldPolicy.STATUS_SCHEDULED &&
                    candidate.seats_left >= requiredSeats &&
                    candidate.depart_ts > (currentLogicalTime() ?: 0L)
            }
            .sortedWith(compareBy<Trip> { it.price }.thenBy { it.depart_ts })
    }

    suspend fun acceptRebooking(
        orderId: String,
        caseId: String,
        replacementTripId: String,
        actor: String,
        expectedWriteGeneration: String? = null,
    ): TicketMutationResult {
        val writeGeneration = captureWriteGeneration(expectedWriteGeneration)
            ?: return TicketMutationResult(false, error = "reset_in_progress")
        val result = database.withTransaction {
            if (!mayCommitWrite(writeGeneration)) return@withTransaction TicketMutationResult(false, error = "episode_changed")
            val order = database.ticketOrderDao().getById(orderId)
                ?: return@withTransaction TicketMutationResult(false, error = "order_not_found")
            val case = database.disruptionCaseDao().getById(caseId)
                ?: return@withTransaction TicketMutationResult(false, error = "disruption_not_found", order = order)
            if (case.order_id != orderId) return@withTransaction TicketMutationResult(false, error = "disruption_order_mismatch", order = order)
            val previousRevision = loadRevision(caseId)
            previousRevision?.let { previous ->
                if (previous.state !in setOf("failed", "withdrawn")) return@withTransaction if (previous.replacement.trip_id == replacementTripId)
                    TicketMutationResult(true, duplicate = true, order = order)
                else TicketMutationResult(false, error = "rebooking_in_progress", order = order)
            }
            if (case.original_trip_id != order.trip_id) return@withTransaction TicketMutationResult(false, error = "disruption_order_mismatch", order = order)
            if (case.status != "open") return@withTransaction TicketMutationResult(false, error = "disruption_already_decided", order = order)
            if (order.status != "paid") return@withTransaction TicketMutationResult(false, error = "order_not_settled", order = order)
            val replacement = database.tripDao().getById(replacementTripId)
                ?: return@withTransaction TicketMutationResult(false, error = "replacement_not_found", order = order)
            val original = database.tripDao().getById(case.original_trip_id)
                ?: return@withTransaction TicketMutationResult(false, error = "original_trip_not_found", order = order)
            if (replacement.trip_id == original.trip_id || replacement.service_status != TicketWorldPolicy.STATUS_SCHEDULED || replacement.seats_left < order.traveler_count ||
                TicketWorldPolicy.effectiveDepartAt(replacement.depart_ts, replacement.delay_min) <= (currentLogicalTime() ?: Long.MAX_VALUE)) {
                return@withTransaction TicketMutationResult(false, error = "replacement_unavailable", order = order)
            }
            if (replacement.mode != original.mode || replacement.origin != original.origin || replacement.destination != original.destination) {
                return@withTransaction TicketMutationResult(false, error = "replacement_route_mismatch", order = order)
            }
            val oldQuote = FlightFarePolicy.saved(order.fare_quote_json)
            val replacementQuote = try {
                oldQuote?.let { FlightFarePolicy.quote(replacement, it.fare.id, it.baggage.map { bag -> bag.selection }, it.insurance?.id ?: "none") }
            } catch (_: IllegalArgumentException) {
                return@withTransaction TicketMutationResult(false, error = "fare_unavailable", order = order)
            }
            val now = nextOperationTime()
            database.tripDao().update(replacement.copy(seats_left = replacement.seats_left - order.traveler_count, resource_version = replacement.resource_version + 1, last_updated_at = now))
            val replacementTotal = replacementQuote?.let { it.totalMinor / 100.0 } ?: replacement.price * order.traveler_count
            val updatedOrder = order.copy(
                trip_id = replacement.trip_id,
                mode = replacement.mode,
                carrier = replacement.carrier,
                origin = replacement.origin,
                destination = replacement.destination,
                depart_ts = replacement.depart_ts,
                cabin_class = replacement.cabin_class,
                price = replacementTotal,
                unit_price = replacementQuote?.let { it.unitFareMinor / 100.0 } ?: replacement.price,
                fare_quote_json = replacementQuote?.let(FlightFarePolicy::json).orEmpty(),
                quote_resource_version = replacement.resource_version,
                fare_brand_snapshot = replacementQuote?.fare?.title ?: replacement.fare_brand,
                baggage_policy_snapshot = replacementQuote?.fare?.let(FlightFarePolicy::baggageRules) ?: replacement.baggage_policy,
                change_policy_snapshot = replacementQuote?.fare?.let(FlightFarePolicy::changeRules) ?: replacement.change_policy,
                refund_policy_snapshot = replacementQuote?.fare?.let(FlightFarePolicy::refundRules) ?: replacement.refund_policy,
                status = "paid",
                journey_status = TicketWorldPolicy.JOURNEY_UPCOMING,
                updated_at = now,
            )
            val difference = ticketMinor(replacementTotal) - ticketMinor(order.price)
            previousRevision?.let { previous ->
                database.appRuntimeStateDao().insert(AppRuntimeState("ticket_rebooking_history_v1:${previous.id}", gson.toJson(previous)))
            }
            val revisionId = "rebook_${java.util.UUID.randomUUID()}"
            val refundLegs = if (difference < 0) allocateTicketRefund(settlementLegs(order), -difference) else emptyList()
            val revision = TicketRebookingRevision(revisionId, caseId, orderId, order, updatedOrder,
                difference, "ticket_adjustment_$revisionId", if (difference > 0) "awaiting_payment" else if (difference < 0) "awaiting_refund" else "completed", refundLegs)
            saveRevision(revision)
            if (difference == 0L) completeRevision(revision)
            else {
                database.ticketOrderDao().update(order.copy(status = "rebooking_pending", updated_at = now))
                database.disruptionCaseDao().update(case.copy(status = "settlement_pending", selected_trip_id = replacement.trip_id, updated_at = now))
                if (difference > 0) {
                    val details = "Supplemental fare for rebooking ${order.origin} to ${order.destination}. " +
                        "Original ticket ${order.trip_id}: USD ${order.price}; replacement ${replacement.trip_id}: USD $replacementTotal; " +
                        "additional amount only: USD ${difference / 100.0}. The original payment is retained. " +
                        "Departure ${java.time.Instant.ofEpochMilli(replacement.depart_ts)}; travelers ${order.traveler_count}: " +
                        database.orderTravelerDao().getForOrder(order.order_id).joinToString(", ") { it.name }.take(500) + "."
                    val request = PaymentProtocol.InitiateRequest("ticket-adjustment:$revisionId", PACKAGE_NAME,
                        revision.paymentHandle, replacement.carrier, difference / 100.0, difference / 100.0, details)
                    database.appRuntimeStateDao().insert(AppRuntimeState("ticket_checkout_v1:${revision.paymentHandle}", gson.toJson(request)))
                }
            }
            database.auditEventDao().insert(AuditEvent(event_type = "rebooking_revision_created", details = gson.toJson(mapOf("revision_id" to revisionId,
                "order_id" to orderId, "original_trip_id" to order.trip_id, "replacement_trip_id" to replacement.trip_id,
                "original_price_minor" to ticketMinor(order.price), "new_price_minor" to ticketMinor(replacementTotal), "adjustment_minor" to difference,
                "actor" to actor)), timestamp = now))
            TicketMutationResult(true, changed = true, trip = replacement, order = database.ticketOrderDao().getById(orderId))
        }
        if (result.accepted && mayCommitWrite(writeGeneration)) reconcilePaymentHandoffs()
        if (result.changed && mayCommitWrite(writeGeneration)) priceAlerts.evaluate()
        return result
    }

    suspend fun declineRebooking(
        orderId: String,
        caseId: String,
        actor: String,
        expectedWriteGeneration: String? = null,
    ): TicketMutationResult {
        val writeGeneration = captureWriteGeneration(expectedWriteGeneration)
            ?: return TicketMutationResult(false, error = "reset_in_progress")
        val result = database.withTransaction {
            if (!mayCommitWrite(writeGeneration)) return@withTransaction TicketMutationResult(false, error = "episode_changed")
            val order = database.ticketOrderDao().getById(orderId) ?: return@withTransaction TicketMutationResult(false, error = "order_not_found")
            val case = database.disruptionCaseDao().getById(caseId) ?: return@withTransaction TicketMutationResult(false, error = "disruption_not_found", order = order)
            if (case.order_id != orderId || case.status != "open") return@withTransaction TicketMutationResult(false, error = "disruption_already_decided", order = order)
            val now = nextOperationTime()
            database.disruptionCaseDao().update(case.copy(status = "declined", updated_at = now))
            database.auditEventDao().insert(AuditEvent(event_type = "rebooking_declined", details = gson.toJson(mapOf("case_id" to caseId, "order_id" to orderId, "actor" to actor)), timestamp = now))
            TicketMutationResult(true, changed = true, order = order)
        }
        return result
    }

    suspend fun reconcileTime(
        now: Long? = null,
        emitNotifications: Boolean = true,
        expectedWriteGeneration: String? = null,
    ): List<Trip> {
        val writeGeneration = captureWriteGeneration(expectedWriteGeneration) ?: return emptyList()
        val effectiveNow = now ?: currentLogicalTime() ?: return emptyList()
        val changed = database.withTransaction {
            if (!mayCommitWrite(writeGeneration)) return@withTransaction emptyList()
            database.appRuntimeStateDao().insert(AppRuntimeState("last_sync_at", effectiveNow.toString()))
            database.appRuntimeStateDao().insert(AppRuntimeState("logical_time_ms", effectiveNow.toString()))
            advanceOperationClock(effectiveNow)
            database.tripDao().getAll().mapNotNull { trip ->
                val status = TicketWorldPolicy.statusAt(
                    trip.service_status,
                    trip.depart_ts,
                    trip.arrive_ts,
                    trip.delay_min,
                    effectiveNow,
                )
                if (status == trip.service_status) return@mapNotNull null
                val updated = trip.copy(
                    service_status = status,
                    resource_version = trip.resource_version + 1,
                    last_updated_at = effectiveNow,
                )
                database.tripDao().update(updated)
                database.ticketOrderDao().setJourneyStatusForTrip(
                    trip.trip_id,
                    TicketWorldPolicy.journeyStatus(status),
                    effectiveNow,
                )
                cancelUnavailablePendingOrders(updated, effectiveNow)
                database.auditEventDao().insert(
                    AuditEvent(
                        event_type = "trip_time_transition",
                        details = gson.toJson(
                            mapOf("trip_id" to trip.trip_id, "from" to trip.service_status, "to" to status)
                        ),
                        timestamp = effectiveNow,
                    )
                )
                updated
            }
        }
        if (emitNotifications) {
            changed.filter { trip -> shouldNotifyJourney(trip) }.forEach { trip ->
                EffectEmitter.emit(
                    context,
                    PACKAGE_NAME,
                    "trip_${trip.service_status}",
                    "trip_${trip.trip_id}",
                    worldSummary(trip),
                    "android_alarm",
                    effectiveNow,
                )
            }
        }
        if (changed.isNotEmpty()) {
            reconcilePaymentHandoffs()
            priceAlerts.evaluate()
        }
        scheduleNextWorldWake(effectiveNow)
        return changed
    }

    suspend fun saveTravelerProfile(
        profile: TravelerProfile,
        expectedWriteGeneration: String? = null,
    ): Boolean {
        val writeGeneration = captureWriteGeneration(expectedWriteGeneration) ?: return false
        return database.withTransaction {
            if (!mayCommitWrite(writeGeneration)) return@withTransaction false
            val number = TravelDocumentPolicy.normalize(profile.document_number)
            if (profile.name.isBlank() || !TravelDocumentPolicy.valid(profile.document_type, number)) return@withTransaction false
            database.travelerProfileDao().upsert(profile.copy(document_number = number,
                document_last4 = TravelDocumentPolicy.last4(number), updated_at = nextOperationTime()))
            true
        }
    }

    fun currentLogicalTime(): Long? = database.appRuntimeStateDao()
        .get("logical_time_ms")
        ?.value
        ?.toLongOrNull()
        ?.takeIf { it > 0L }
        ?.let { com.dynamicworld.systemstate.AppClock.now(it) }

    private fun canonicalGenerationToken(): String? {
        val dao = database.appRuntimeStateDao()
        if (dao.get(RESET_IN_PROGRESS_KEY) != null) return null
        return dao.get(RESET_GENERATION_KEY)?.value
            ?: listOf(
                dao.get("task_id")?.value.orEmpty(),
                dao.get("episode_id")?.value.orEmpty(),
            ).joinToString("@").takeIf { it != "@" }
    }

    private fun captureWriteGeneration(expectedGeneration: String? = null): String? {
        val token = canonicalGenerationToken() ?: return null
        if (expectedGeneration != null && token != expectedGeneration) return null
        return TicketResetGate.captureWriteGeneration(token)
    }

    private fun mayCommitWrite(expectedGeneration: String): Boolean {
        if (!TicketResetGate.mayCommit(expectedGeneration)) return false
        return canonicalGenerationToken() == expectedGeneration
    }

    /**
     * Android carries the simulated date. Preserve operation ordering while
     * following later Android advances even if this App received no event.
     */
    private fun nextOperationTime(): Long {
        val dao = database.appRuntimeStateDao()
        val next = com.dynamicworld.systemstate.AppClock.now(TicketLogicalClock.next(
            operationClock = dao.get("operation_clock_ms")?.value,
            logicalTime = dao.get("logical_time_ms")?.value,
            lastSync = dao.get("last_sync_at")?.value,
            fallbackLogicalMs = currentLogicalTime()
                ?: error("Ticket scenario clock is unavailable"),
        ))
        dao.insert(AppRuntimeState("operation_clock_ms", next.toString()))
        return next
    }

    private fun advanceOperationClock(observedTime: Long) {
        val dao = database.appRuntimeStateDao()
        val advanced = TicketLogicalClock.advance(
            operationClock = dao.get("operation_clock_ms")?.value,
            observedTime = observedTime,
        )
        dao.insert(AppRuntimeState("operation_clock_ms", advanced.toString()))
    }

    private fun scheduleNextWorldWake(now: Long? = null) {
        val effectiveNow = now ?: currentLogicalTime() ?: return
        val next = database.tripDao().getAll().mapNotNull { trip ->
            TicketWorldPolicy.nextTransitionAt(
                trip.service_status,
                trip.depart_ts,
                trip.arrive_ts,
                trip.delay_min,
                effectiveNow,
            )
        }.minOrNull()
        OsWakeScheduler.schedule(
            context,
            TIME_ACTION,
            "com.dynamicworld.ticketbooking.receiver.TicketTimeReceiver",
            next,
            TIME_REQUEST_CODE,
        )
    }

    private fun worldSummary(trip: Trip): String = TicketJourneyNotice.summary(trip, flightDate(trip))

    private fun queuePaymentCheckout(order: TicketOrder, summary: String) {
        val request = PaymentProtocol.InitiateRequest("ticket:${order.order_handle}", PACKAGE_NAME, order.order_handle,
            order.carrier, order.price, order.price, summary)
        database.appRuntimeStateDao().insert(AppRuntimeState("ticket_checkout_v1:${order.order_handle}", gson.toJson(request)))
    }

    private suspend fun raisePaymentCheckout(order: TicketOrder) {
        val request = database.appRuntimeStateDao().get("ticket_checkout_v1:${order.order_handle}")?.value
            ?.let { gson.fromJson(it, PaymentProtocol.InitiateRequest::class.java) }
            ?: PaymentProtocol.InitiateRequest("ticket:${order.order_handle}", PACKAGE_NAME, order.order_handle,
                order.carrier, order.price, order.price,
                database.appRuntimeStateDao().get(com.dynamicworld.paymentprotocol.CheckoutSummary.key(order.order_handle))?.value.orEmpty())
        paymentDispatch(context, PaymentIntents.initiate(request))
    }

    /** Recovery dispatches stable committed payloads, never reserves another seat. */
    private fun serviceAcceptsPayment(trip: Trip): Boolean = TicketWorldPolicy.canBook(
        trip.service_status, trip.depart_ts, trip.delay_min, 1, 1, currentLogicalTime() ?: Long.MAX_VALUE,
    )

    /** Called inside the caller's transaction; paid tickets retain disruption/rebooking choices. */
    private fun cancelUnavailablePendingOrders(trip: Trip, now: Long) {
        if (serviceAcceptsPayment(trip)) return
        database.ticketOrderDao().getByTripId(trip.trip_id).filter { it.status == "pending_payment" }.forEach { order ->
            val cancelled = order.copy(status = "cancelled", updated_at = now)
            database.ticketOrderDao().update(cancelled)
            queueCheckoutWithdrawal(cancelled, trip.status_reason.ifBlank { "Service is no longer available" })
            database.auditEventDao().insert(AuditEvent(
                event_type = "ticket_unpaid_service_closed",
                details = gson.toJson(mapOf("order_id" to order.order_id, "trip_id" to trip.trip_id, "service_status" to trip.service_status)),
                timestamp = now,
            ))
        }
        database.appRuntimeStateDao().getAll().filter { it.key.startsWith("ticket_rebooking_v1:") }
            .map { gson.fromJson(it.value, TicketRebookingRevision::class.java) }
            .filter { it.state == "awaiting_payment" && it.replacement.trip_id == trip.trip_id }
            .forEach { withdrawUnpaidRevision(it, now, trip.status_reason.ifBlank { "Replacement service is no longer available" }) }
    }

    private fun queueCheckoutWithdrawal(order: TicketOrder, reason: String) = queueCheckoutWithdrawal(order.order_handle, reason)

    private fun queueCheckoutWithdrawal(handle: String, reason: String) {
        val key = "ticket_withdraw_v1:$handle"
        if (database.appRuntimeStateDao().get(key) != null) return
        database.appRuntimeStateDao().insert(AppRuntimeState(key, gson.toJson(PaymentProtocol.WithdrawRequest(
            "ticket-withdraw:$handle", PACKAGE_NAME, handle,
            reason.replace("\u0000", "").take(500),
        ))))
    }

    suspend fun ackCheckoutWithdrawal(ack: PaymentProtocol.WithdrawResult): Boolean {
        val generation = captureWriteGeneration() ?: return false
        return database.withTransaction {
            if (!mayCommitWrite(generation)) return@withTransaction false
            val key = "ticket_withdraw_v1:${ack.orderHandle}"
            val raw = database.appRuntimeStateDao().get(key)?.value ?: return@withTransaction false
            val request = gson.fromJson(raw, PaymentProtocol.WithdrawRequest::class.java)
            if (request.idempotencyKey != ack.idempotencyKey || ack.outcome !in setOf("closed", "already_paid")) return@withTransaction false
            database.appRuntimeStateDao().delete(key)
            database.auditEventDao().insert(AuditEvent(
                event_type = "ticket_checkout_withdrawn",
                details = gson.toJson(ack), timestamp = nextOperationTime(),
            ))
            true
        }
    }

    suspend fun reconcilePaymentHandoffs() {
        val generation = captureWriteGeneration() ?: return
        database.withTransaction {
            if (!mayCommitWrite(generation)) return@withTransaction
            database.tripDao().getAll().forEach { cancelUnavailablePendingOrders(it, currentLogicalTime() ?: return@forEach) }
        }
        for (row in database.appRuntimeStateDao().getAll().filter { it.key.startsWith("ticket_withdraw_v1:") }) {
            if (!mayCommitWrite(generation)) return
            paymentDispatch(context, PaymentIntents.withdraw(gson.fromJson(row.value, PaymentProtocol.WithdrawRequest::class.java)))
        }
        for (order in database.ticketOrderDao().getAll()) {
            if (!mayCommitWrite(generation)) return
            if (order.status == "pending_payment") raisePaymentCheckout(order)
        }
        for (row in database.appRuntimeStateDao().getAll().filter { it.key.startsWith("ticket_cancellation_v1:") }) {
            if (!mayCommitWrite(generation)) return
            val cancellation = gson.fromJson(row.value, TicketCancellationSettlement::class.java)
            for (leg in cancellation.refunds.filterNot { it.acknowledged }) {
                paymentDispatch(context, PaymentIntents.refund(PaymentProtocol.RefundRequest(
                    "ticket-cancel:${cancellation.id}:${leg.handle}", PACKAGE_NAME, leg.handle,
                    leg.amountMinor / 100.0, "Journey cancelled by user", cancellation.id)))
            }
        }
        for (row in database.appRuntimeStateDao().getAll().filter { it.key.startsWith("ticket_rebooking_v1:") || it.key.startsWith("ticket_rebooking_history_v1:") }
            .sortedBy { it.key.startsWith("ticket_rebooking_history_v1:") }
            .distinctBy { gson.fromJson(it.value, TicketRebookingRevision::class.java).id }) {
            if (!mayCommitWrite(generation)) return
            val revision = gson.fromJson(row.value, TicketRebookingRevision::class.java)
            if (revision.state == "awaiting_payment") {
                database.appRuntimeStateDao().get("ticket_checkout_v1:${revision.paymentHandle}")?.value?.let {
                    paymentDispatch(context, PaymentIntents.initiate(gson.fromJson(it, PaymentProtocol.InitiateRequest::class.java)))
                }
            } else if (revision.state in setOf("awaiting_refund", "withdrawn")) {
                revision.refunds.filterNot { it.acknowledged }.forEach { leg ->
                    paymentDispatch(context, PaymentIntents.refund(revisionRefundRequest(revision, leg)))
                }
            }
        }
    }

    suspend fun reviewPaymentHandle(orderId: String): String? {
        reconcilePaymentHandoffs()
        val order = database.ticketOrderDao().getById(orderId) ?: return null
        val pending = database.appRuntimeStateDao().getAll().filter { it.key.startsWith("ticket_rebooking_v1:") }
            .map { gson.fromJson(it.value, TicketRebookingRevision::class.java) }
            .firstOrNull { it.orderId == orderId && it.state == "awaiting_payment" }
        return pending?.paymentHandle ?: order.order_handle.takeIf { order.status == "pending_payment" }
    }

    private fun loadRevision(caseId: String): TicketRebookingRevision? = database.appRuntimeStateDao()
        .get("ticket_rebooking_v1:$caseId")?.value?.let { gson.fromJson(it, TicketRebookingRevision::class.java) }
    private fun saveRevision(revision: TicketRebookingRevision) = database.appRuntimeStateDao().insert(
        AppRuntimeState("ticket_rebooking_v1:${revision.caseId}", gson.toJson(revision)))

    private fun updateRevision(revision: TicketRebookingRevision) {
        val key = if (loadRevision(revision.caseId)?.id == revision.id) "ticket_rebooking_v1:${revision.caseId}"
            else "ticket_rebooking_history_v1:${revision.id}"
        database.appRuntimeStateDao().insert(AppRuntimeState(key, gson.toJson(revision)))
    }

    private fun withdrawUnpaidRevision(revision: TicketRebookingRevision, now: Long, reason: String): TicketRebookingRevision {
        if (revision.state != "awaiting_payment") return revision
        val replacement = database.tripDao().getById(revision.replacement.trip_id)
        if (replacement != null && serviceAcceptsPayment(replacement)) {
            database.tripDao().update(replacement.copy(seats_left = replacement.seats_left + revision.original.traveler_count,
                resource_version = replacement.resource_version + 1, last_updated_at = now))
        }
        database.ticketOrderDao().getById(revision.orderId)?.takeIf { it.status == "rebooking_pending" }?.let {
            database.ticketOrderDao().update(revision.original.copy(updated_at = now))
        }
        database.disruptionCaseDao().getById(revision.caseId)?.let {
            database.disruptionCaseDao().update(it.copy(status = "open", selected_trip_id = "", updated_at = now))
        }
        val withdrawn = revision.copy(state = "withdrawn")
        updateRevision(withdrawn)
        queueCheckoutWithdrawal(revision.paymentHandle, reason)
        return withdrawn
    }
    private fun settlementLegs(order: TicketOrder): List<TicketSettlementLeg> = database.appRuntimeStateDao()
        .get("ticket_settlement_v1:${order.order_id}")?.value?.let {
            gson.fromJson(it, object : com.google.gson.reflect.TypeToken<List<TicketSettlementLeg>>() {}.type)
        } ?: listOf(TicketSettlementLeg(order.order_handle, ticketMinor(order.settled_amount.takeIf { it > 0 } ?: order.price),
            checkoutId = order.checkout_id, paymentId = order.payment_id, callbackVersion = order.payment_result_version))
    private fun saveSettlementLegs(orderId: String, legs: List<TicketSettlementLeg>) = database.appRuntimeStateDao().insert(
        AppRuntimeState("ticket_settlement_v1:$orderId", gson.toJson(legs)))

    /** Runs inside the caller's Room transaction. */
    private fun completeRevision(revision: TicketRebookingRevision) {
        val now = nextOperationTime()
        val currentTrip = database.tripDao().getById(revision.replacement.trip_id)
        if (revision.state == "awaiting_refund" && currentTrip?.let(::serviceAcceptsPayment) != true) {
            // The real fare refund has already settled. Do not invent a reverse
            // charge or move the booking to an unavailable replacement.
            database.ticketOrderDao().update(revision.original.copy(status = "rebooking_attention", updated_at = now))
            database.disruptionCaseDao().getById(revision.caseId)?.let {
                database.disruptionCaseDao().update(it.copy(status = "settlement_attention", selected_trip_id = "", updated_at = now))
            }
            updateRevision(revision.copy(state = "unavailable_after_refund"))
            return
        }
        val journey = currentTrip?.service_status?.let(TicketWorldPolicy::journeyStatus) ?: "disrupted"
        database.ticketOrderDao().update(revision.replacement.copy(status = "paid", journey_status = journey,
            settled_amount = revision.replacement.price, updated_at = now))
        database.disruptionCaseDao().getById(revision.caseId)?.let {
            database.disruptionCaseDao().update(it.copy(status = "accepted", selected_trip_id = revision.replacement.trip_id, updated_at = now))
        }
        database.tripDao().getById(revision.original.trip_id)?.takeIf { it.service_status != TicketWorldPolicy.STATUS_CANCELLED }?.let {
            database.tripDao().update(it.copy(seats_left = it.seats_left + revision.original.traveler_count,
                resource_version = it.resource_version + 1, last_updated_at = now))
        }
        saveRevision(revision.copy(state = "completed"))
        if (journey == "disrupted") database.disruptionCaseDao().insert(DisruptionCase(
            "disruption_${revision.orderId}_${currentTrip?.resource_version ?: 0}_${revision.id}", revision.orderId,
            revision.replacement.trip_id, currentTrip?.status_reason?.ifBlank { "Replacement service cancelled" } ?: "Replacement service unavailable",
            currentTrip?.resource_version ?: 0, opened_at = now, updated_at = now,
        ))
    }

    private fun applyCancellationResult(callback: PaymentProtocol.CallbackResult): TicketMutationResult? {
        if (!callback.adjustmentId.startsWith("cancel_")) return null
        val row = database.appRuntimeStateDao().getAll().firstOrNull { it.key.startsWith("ticket_cancellation_v1:") &&
            gson.fromJson(it.value, TicketCancellationSettlement::class.java).id == callback.adjustmentId } ?: return null
        val cancellation = gson.fromJson(row.value, TicketCancellationSettlement::class.java)
        val order = database.ticketOrderDao().getById(cancellation.orderId) ?: return TicketMutationResult(false, error = "order_not_found")
        if (callback.receiptId in cancellation.receiptIds) return TicketMutationResult(true, duplicate = true, order = order)
        val refund = cancellation.refunds.firstOrNull { it.handle == callback.orderHandle }
            ?: return TicketMutationResult(false, error = "refund_leg_not_found", order = order)
        if (refund.acknowledged) return TicketMutationResult(true, duplicate = true, order = order)
        val legs = settlementLegs(order)
        val leg = legs.firstOrNull { it.handle == callback.orderHandle } ?: return TicketMutationResult(false, error = "settlement_leg_not_found", order = order)
        if (callback.status !in setOf("refunded", "partially_refunded") || ticketMinor(callback.amount) != refund.amountMinor ||
            callback.version <= leg.callbackVersion || leg.checkoutId.isNotBlank() && leg.checkoutId != callback.checkoutId)
            return TicketMutationResult(false, error = "invalid_refund_result", order = order)
        saveSettlementLegs(order.order_id, legs.map { if (it.handle == leg.handle) it.copy(refundedMinor = it.refundedMinor + refund.amountMinor, callbackVersion = callback.version) else it })
        val updated = cancellation.copy(refunds = cancellation.refunds.map { if (it.handle == refund.handle) it.copy(acknowledged = true) else it }, receiptIds = cancellation.receiptIds + callback.receiptId)
        database.appRuntimeStateDao().insert(AppRuntimeState(row.key, gson.toJson(updated)))
        val updatedOrder = order.copy(status = if (updated.refunds.all { it.acknowledged }) "refunded" else "refund_pending", updated_at = nextOperationTime())
        database.ticketOrderDao().update(updatedOrder)
        database.auditEventDao().insert(AuditEvent(event_type = "ticket_refund_leg_result", details = gson.toJson(callback), timestamp = nextOperationTime()))
        return TicketMutationResult(true, changed = true, order = updatedOrder)
    }

    private fun applyAdjustmentResult(callback: PaymentProtocol.CallbackResult): TicketMutationResult? {
        var revision = database.appRuntimeStateDao().getAll().filter { it.key.startsWith("ticket_rebooking_v1:") || it.key.startsWith("ticket_rebooking_history_v1:") }
            .sortedBy { it.key.startsWith("ticket_rebooking_history_v1:") }
            .map { gson.fromJson(it.value, TicketRebookingRevision::class.java) }
            .firstOrNull { if (callback.adjustmentId.isNotBlank()) it.id == callback.adjustmentId else it.paymentHandle == callback.orderHandle }
            ?: return null
        val order = database.ticketOrderDao().getById(revision.orderId)
            ?: return TicketMutationResult(false, error = "order_not_found")
        if (callback.receiptId in revision.receiptIds) return TicketMutationResult(true, duplicate = true, order = order)
        if (revision.state == "awaiting_payment" && database.tripDao().getById(revision.replacement.trip_id)?.let(::serviceAcceptsPayment) != true) {
            revision = withdrawUnpaidRevision(revision, nextOperationTime(), "Replacement service is no longer available")
        }
        if (revision.state == "withdrawn") {
            if (callback.orderHandle != revision.paymentHandle || ticketMinor(callback.amount) != revision.differenceMinor)
                return TicketMutationResult(false, error = "adjustment_amount_mismatch", order = order)
            val previous = revision.compensationLeg
            if (callback.status == "paid") {
                if (previous != null) return TicketMutationResult(true, duplicate = true, order = database.ticketOrderDao().getById(order.order_id))
                updateRevision(revision.copy(compensationLeg = TicketSettlementLeg(callback.orderHandle, ticketMinor(callback.amount),
                    checkoutId = callback.checkoutId, paymentId = callback.paymentId, callbackVersion = callback.version),
                    refunds = listOf(TicketRefundLeg(callback.orderHandle, ticketMinor(callback.amount))), receiptIds = revision.receiptIds + callback.receiptId))
            } else if (callback.status in setOf("refunded", "partially_refunded")) {
                if (previous == null || previous.checkoutId != callback.checkoutId || previous.paymentId != callback.paymentId ||
                    callback.version <= previous.callbackVersion) return TicketMutationResult(false, error = "invalid_refund_result", order = order)
                updateRevision(revision.copy(compensationLeg = previous.copy(refundedMinor = ticketMinor(callback.amount), callbackVersion = callback.version),
                    refunds = revision.refunds.map { it.copy(acknowledged = true) }, receiptIds = revision.receiptIds + callback.receiptId))
            } else if (callback.status in setOf("failed", "declined")) updateRevision(revision.copy(receiptIds = revision.receiptIds + callback.receiptId))
            return TicketMutationResult(true, changed = true, order = database.ticketOrderDao().getById(order.order_id))
        }
        if (revision.state == "cancelled" && callback.status == "paid" && callback.orderHandle == revision.paymentHandle && ticketMinor(callback.amount) == revision.differenceMinor) {
            // Cancellation and explicit confirmation can cross. Compensate the newly
            // settled leg without resurrecting the replacement or reserving its seats.
            val legs = settlementLegs(order)
            if (legs.none { it.handle == callback.orderHandle }) saveSettlementLegs(order.order_id, legs + TicketSettlementLeg(
                callback.orderHandle, ticketMinor(callback.amount), checkoutId = callback.checkoutId, paymentId = callback.paymentId, callbackVersion = callback.version))
            val key = "ticket_cancellation_v1:${order.order_id}"
            val previous = database.appRuntimeStateDao().get(key)?.value?.let { gson.fromJson(it, TicketCancellationSettlement::class.java) }
                ?: TicketCancellationSettlement("cancel_${order.order_id}", order.order_id, emptyList())
            database.appRuntimeStateDao().insert(AppRuntimeState(key, gson.toJson(previous.copy(refunds = previous.refunds + TicketRefundLeg(callback.orderHandle, ticketMinor(callback.amount))))))
            saveRevision(revision.copy(receiptIds = revision.receiptIds + callback.receiptId))
            database.ticketOrderDao().update(order.copy(status = "refund_pending", updated_at = nextOperationTime()))
            return TicketMutationResult(true, changed = true, order = database.ticketOrderDao().getById(order.order_id))
        }
        if (revision.state !in setOf("awaiting_payment", "awaiting_refund")) return TicketMutationResult(false, error = "revision_already_settled", order = order)
        if (revision.state == "awaiting_payment") {
            if (callback.orderHandle != revision.paymentHandle || ticketMinor(callback.amount) != revision.differenceMinor)
                return TicketMutationResult(false, error = "adjustment_amount_mismatch", order = order)
            if (callback.status == "failed") {
                val withdrawn = withdrawUnpaidRevision(revision, nextOperationTime(), "Rebooking payment request closed")
                updateRevision(withdrawn.copy(receiptIds = withdrawn.receiptIds + callback.receiptId))
                return TicketMutationResult(true, changed = true, order = database.ticketOrderDao().getById(order.order_id))
            }
            if (callback.status != "paid") return TicketMutationResult(true, order = order) // Declines remain reviewable/retryable; no itinerary was changed.
            val legs = settlementLegs(revision.original) + TicketSettlementLeg(callback.orderHandle, ticketMinor(callback.amount),
                checkoutId = callback.checkoutId, paymentId = callback.paymentId, callbackVersion = callback.version)
            saveSettlementLegs(order.order_id, legs)
            completeRevision(revision.copy(receiptIds = revision.receiptIds + callback.receiptId))
        } else {
            val refund = revision.refunds.firstOrNull { it.handle == callback.orderHandle }
                ?: return TicketMutationResult(false, error = "refund_leg_not_found", order = order)
            if (callback.status !in setOf("refunded", "partially_refunded") || ticketMinor(callback.amount) != refund.amountMinor)
                return TicketMutationResult(false, error = "refund_amount_mismatch", order = order)
            if (refund.acknowledged) return TicketMutationResult(true, duplicate = true, order = order)
            val legs = settlementLegs(revision.original)
            val originalLeg = legs.firstOrNull { it.handle == refund.handle }
                ?: return TicketMutationResult(false, error = "settlement_leg_not_found", order = order)
            if (originalLeg.checkoutId.isNotBlank() && originalLeg.checkoutId != callback.checkoutId || callback.version <= originalLeg.callbackVersion)
                return TicketMutationResult(false, error = "stale_adjustment_result", order = order)
            saveSettlementLegs(order.order_id, legs.map { if (it.handle == refund.handle) it.copy(
                refundedMinor = it.refundedMinor + refund.amountMinor, callbackVersion = callback.version) else it })
            val updated = revision.copy(refunds = revision.refunds.map { if (it.handle == refund.handle) it.copy(acknowledged = true) else it },
                receiptIds = revision.receiptIds + callback.receiptId)
            if (updated.refunds.all { it.acknowledged }) completeRevision(updated) else saveRevision(updated)
        }
        database.auditEventDao().insert(AuditEvent(event_type = "ticket_adjustment_result", details = gson.toJson(callback), timestamp = nextOperationTime()))
        return TicketMutationResult(true, changed = true, order = database.ticketOrderDao().getById(order.order_id))
    }

    companion object {
        const val TIME_ACTION = "com.dynamicworld.ticketbooking.TIME_TRANSITION"
        const val LAST_SEARCH_STATE_KEY = "last_search_json"
        const val RESET_GENERATION_KEY = "reset_generation"
        const val RESET_IN_PROGRESS_KEY = "reset_in_progress"
        private const val TIME_REQUEST_CODE = 34017
        private const val PACKAGE_NAME = "com.dynamicworld.ticketbooking"
        private val resetMutex = Mutex()
    }
}

internal object TicketLogicalClock {
    fun next(
        operationClock: String?,
        logicalTime: String?,
        lastSync: String?,
        fallbackLogicalMs: Long,
    ): Long {
        val base = listOfNotNull(
            operationClock?.toLongOrNull(),
            logicalTime?.toLongOrNull(),
            lastSync?.toLongOrNull(),
        ).maxOrNull()
        return base?.plus(1L) ?: fallbackLogicalMs
    }

    fun advance(operationClock: String?, observedTime: Long): Long =
        maxOf(operationClock?.toLongOrNull() ?: observedTime, observedTime)
}
