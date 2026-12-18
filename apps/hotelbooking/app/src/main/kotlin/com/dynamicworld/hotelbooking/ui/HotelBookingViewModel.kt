package com.dynamicworld.hotelbooking.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.room.withTransaction
import com.dynamicworld.hotelbooking.database.AppDatabase
import com.dynamicworld.hotelbooking.database.entities.*
import com.dynamicworld.hotelbooking.domain.CreateBookingRequest
import com.dynamicworld.hotelbooking.domain.HotelCancellationGuard
import com.dynamicworld.hotelbooking.domain.HotelCancellationQuote
import com.dynamicworld.hotelbooking.domain.HotelBookingGuard
import com.dynamicworld.hotelbooking.domain.HotelBookingQuote
import com.dynamicworld.hotelbooking.domain.HotelBookingDomainService
import com.dynamicworld.hotelbooking.domain.HotelAlertService
import com.dynamicworld.hotelbooking.domain.RoomStayProjection
import com.dynamicworld.hotelbooking.domain.HotelStaySummary
import com.dynamicworld.hotelbooking.domain.summarizeHotelStay
import com.dynamicworld.systemstate.AndroidSystemState
import com.dynamicworld.systemstate.AndroidSystemStateReader
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID

data class HotelBookingUiState(
    val hotels: List<Hotel> = emptyList(),
    val hotelDirectory: List<Hotel> = emptyList(),
    val selectedHotel: Hotel? = null,
    val selectedHotelReviews: List<HotelReview> = emptyList(),
    val roomOffers: List<RoomOffer> = emptyList(),
    val roomStayProjections: Map<String, RoomStayProjection> = emptyMap(),
    val hotelStaySummaries: Map<Long, HotelStaySummary> = emptyMap(),
    val selectedRoomId: String = "",
    val bookingQuote: HotelBookingQuote? = null,
    val bookingSubmitError: String = "",
    val bookingSubmitting: Boolean = false,
    val bookings: List<Booking> = emptyList(),
    val paymentProblems: Map<String, String> = emptyMap(),
    val checkInDate: String = "",
    val checkOutDate: String = "",
    val numGuests: Int? = 1,
    val numRooms: Int? = 1,
    val locationFilter: String = "",
    val draftGuestName: String = "",
    val draftGuestPhone: String = "",
    val draftGuestEmail: String = "",
    val draftSpecialRequests: String = "",
    val draftPassportNumber: String = "",
    val draftCustomerDob: String = "",
    val draftOccupation: String = "",
    val draftLoyaltyId: String = "",
    val logicalTimeMs: Long = 0L,
    val resetGeneration: Long = -1L,
    val savedHotelIds: Set<Long> = emptySet(),
    val alertHotelIds: Set<Long> = emptySet(),
    val mapState: HotelMapState = HotelMapState(),
)

class HotelBookingViewModel(
    application: Application,
    private val database: AppDatabase
) : AndroidViewModel(application) {
    private val _uiState = MutableStateFlow(HotelBookingUiState())
    val uiState: StateFlow<HotelBookingUiState> = _uiState
    private val systemStateReader = AndroidSystemStateReader(application).start()
    val systemState: StateFlow<AndroidSystemState> = systemStateReader.state
    private val domainService = HotelBookingDomainService(application.applicationContext, database)

    init {
        observeHotels()
        observeBookings()
        observeLogicalTime()
        observeResetGeneration()
        observeSavedHotels()
        observeHotelAlerts()
        observeMapState()
        restoreGuiDraft()
        viewModelScope.launch { domainService.deliverPendingEffects() }
    }

    private val guiJournalJson = com.google.gson.Gson()

    /** A retry of an unresolved visible action keeps its identity across coroutine/VM failure. */
    private suspend fun reserveGuiOperation(key: String, payload: Any): String = database.withTransaction {
        val encoded = guiJournalJson.toJson(payload)
        val episode = database.appRuntimeStateDao().get("episode_id")?.value.orEmpty()
        val prior = database.appRuntimeStateDao().get("gui_pending_v1:$key")?.value
            ?.let { org.json.JSONObject(it) }
        if (prior != null && prior.optString("request") == encoded && prior.optString("episode") == episode) {
            return@withTransaction prior.getString("operation_id")
        }
        val operation = "gui_${key.substringBefore(':')}_${UUID.randomUUID()}"
        database.appRuntimeStateDao().insert(com.dynamicworld.hotelbooking.database.entities.AppRuntimeState(
            "gui_pending_v1:$key", org.json.JSONObject().put("operation_id", operation)
                .put("request", encoded).put("episode", episode).toString()))
        operation
    }

    private suspend fun acknowledgeGuiOperation(key: String, operationId: String) = database.withTransaction {
        val prior = database.appRuntimeStateDao().get("gui_pending_v1:$key")?.value
            ?.let { org.json.JSONObject(it) }
        if (prior?.optString("operation_id") == operationId && database.hotelOperationDao().get(operationId) != null) {
            database.appRuntimeStateDao().delete("gui_pending_v1:$key")
        }
    }

    override fun onCleared() {
        super.onCleared()
        systemStateReader.close()
    }

    fun currentLocationFilter(): String {
        val location = systemState.value.location ?: return ""
        return nearestHotelInventoryCity(location.latitude, location.longitude)
    }

    fun refreshLocationPermission() = systemStateReader.refreshPermissionState()

    fun loadHotels() {
        viewModelScope.launch {
            val inventory = database.hotelDao().getAll()
            _uiState.update { state -> projectHotelInventory(state, inventory) }
        }
    }

    fun selectRoom(roomId: String) {
        if (_uiState.value.roomOffers.any { it.room_id == roomId }) {
            _uiState.update { it.copy(selectedRoomId = roomId, bookingQuote = null, bookingSubmitError = "") }
            recordBookingDraft()
        }
    }

    fun filterByLocation(location: String) {
        _uiState.update { state -> applyHotelLocationFilter(state, location) }
    }

    fun setHotelAlerts(hotelId: Long, enabled: Boolean) {
        if (_uiState.value.hotelDirectory.none { it.hotel_id == hotelId }) return
        viewModelScope.launch {
            HotelAlertService(getApplication<Application>(), database).setEnabled(hotelId, enabled)
        }
    }

    fun toggleSavedHotel(hotelId: Long) {
        if (_uiState.value.hotelDirectory.none { it.hotel_id == hotelId }) return
        viewModelScope.launch {
            database.withTransaction {
                val previous = database.savedHotelStateDao().getByHotelId(hotelId)
                val nextSaved = previous?.saved != true
                val now = System.currentTimeMillis()
                database.savedHotelStateDao().upsert(
                    SavedHotelState(
                        hotel_id = hotelId,
                        saved = nextSaved,
                        resource_version = (previous?.resource_version ?: 0) + 1,
                        updated_at = now,
                    )
                )
                database.auditEventDao().insert(
                    AuditEvent(
                        event_type = "hotel_saved_changed",
                        details = "hotel_id=$hotelId saved=$nextSaved actor=user_ui version=${(previous?.resource_version ?: 0) + 1}",
                        timestamp = now,
                    )
                )
            }
        }
    }

    fun updateMapState(city: String, selectedHotelId: Long?, expandedClusterId: String) {
        viewModelScope.launch {
            val previous = database.hotelMapStateDao().get() ?: HotelMapState()
            if (
                previous.selected_city == city &&
                previous.selected_hotel_id == selectedHotelId &&
                previous.expanded_cluster_id == expandedClusterId
            ) return@launch
            val now = System.currentTimeMillis()
            database.hotelMapStateDao().upsert(
                previous.copy(
                    selected_city = city,
                    selected_hotel_id = selectedHotelId,
                    expanded_cluster_id = expandedClusterId,
                    resource_version = previous.resource_version + 1,
                    updated_at = now,
                )
            )
            database.auditEventDao().insert(
                AuditEvent(
                    event_type = "hotel_map_selection_changed",
                    details = "city=$city selected_hotel_id=${selectedHotelId ?: "none"} expanded_cluster_id=${expandedClusterId.ifBlank { "none" }} actor=user_ui version=${previous.resource_version + 1}",
                    timestamp = now,
                )
            )
        }
    }

    fun selectHotel(hotel: Hotel, roomId: String? = null) {
        _uiState.value = _uiState.value.copy(
            selectedHotel = hotel,
            selectedRoomId = roomId ?: _uiState.value.selectedRoomId,
            numGuests = _uiState.value.numGuests ?: 1,
            numRooms = _uiState.value.numRooms ?: 1,
        )
        recordBookingDraft()
        viewModelScope.launch {
            database.hotelReviewDao().observeForHotel(hotel.hotel_id).collect { reviews ->
                if (_uiState.value.selectedHotel?.hotel_id == hotel.hotel_id) {
                    _uiState.update { it.copy(selectedHotelReviews = reviews) }
                }
            }
        }
        viewModelScope.launch {
            database.roomOfferDao().observeForHotel(hotel.hotel_id).collect { rooms ->
                if (_uiState.value.selectedHotel?.hotel_id == hotel.hotel_id) {
                    _uiState.update { state ->
                        state.copy(
                            roomOffers = rooms,
                            selectedRoomId = state.selectedRoomId.takeIf { id -> rooms.any { it.room_id == id } }
                                ?: rooms.firstOrNull { it.available_units > 0 }?.room_id
                                ?: rooms.firstOrNull()?.room_id.orEmpty(),
                        )
                    }
                    recordBookingDraft()
                    refreshStayProjections()
                }
            }
        }
    }

    fun setCheckInDate(date: String) {
        _uiState.value = _uiState.value.copy(checkInDate = date, bookingQuote = null, bookingSubmitError = "")
        recordBookingDraft()
        refreshStayProjections()
    }

    fun setCheckOutDate(date: String) {
        _uiState.value = _uiState.value.copy(checkOutDate = date, bookingQuote = null, bookingSubmitError = "")
        recordBookingDraft()
        refreshStayProjections()
    }

    fun setNumGuests(n: Int?) {
        _uiState.value = _uiState.value.copy(numGuests = n?.takeIf { it >= 1 }, bookingQuote = null, bookingSubmitError = "")
        recordBookingDraft()
    }

    fun setNumRooms(n: Int?) {
        _uiState.value = _uiState.value.copy(numRooms = n?.takeIf { it >= 1 }, bookingQuote = null, bookingSubmitError = "")
        recordBookingDraft()
    }

    fun calculateTotalPrice(): Double {
        val hotel = _uiState.value.selectedHotel ?: return 0.0
        val checkIn = _uiState.value.checkInDate
        val checkOut = _uiState.value.checkOutDate
        if (checkIn.isBlank() || checkOut.isBlank()) return 0.0
        val rooms = _uiState.value.numRooms ?: return 0.0

        val selectedRoom = _uiState.value.roomOffers.firstOrNull { it.room_id == _uiState.value.selectedRoomId }
        val projection = selectedRoom?.let { _uiState.value.roomStayProjections[it.room_id] }
        return try {
            val inDate = LocalDate.parse(checkIn)
            val outDate = LocalDate.parse(checkOut)
            val nights = ChronoUnit.DAYS.between(inDate, outDate).toInt()
            if (nights <= 0) 0.0 else projection?.totalPerRoom?.times(rooms)
                ?: (selectedRoom?.price_per_night ?: hotel.price_per_night) * nights * rooms
        } catch (e: Exception) {
            0.0
        }
    }

    private fun refreshStayProjections() {
        val checkIn = _uiState.value.checkInDate
        val checkOut = _uiState.value.checkOutDate
        val resetGeneration = _uiState.value.resetGeneration
        if (checkIn.isBlank() || checkOut.isBlank()) return
        viewModelScope.launch {
            val byHotel = domainService.allHotelStayProjections(
                checkIn, checkOut, resetGeneration)
            _uiState.update { state ->
                if (
                    state.checkInDate != checkIn ||
                    state.checkOutDate != checkOut ||
                    state.resetGeneration != resetGeneration
                ) state else {
                    state.copy(
                        roomStayProjections = byHotel[state.selectedHotel?.hotel_id].orEmpty()
                            .associateBy(RoomStayProjection::roomId),
                        hotelStaySummaries = byHotel.mapNotNull { (hotelId, rows) ->
                            summarizeHotelStay(hotelId, rows)?.let { hotelId to it }
                        }.toMap(),
                        bookingQuote = null,
                    )
                }
            }
        }
    }

    fun prepareBookingReview(onFinished: (Boolean) -> Unit) {
        val state = _uiState.value
        val hotel = state.selectedHotel
        val guests = state.numGuests
        val rooms = state.numRooms
        if (
            hotel == null || guests == null || rooms == null ||
            state.selectedRoomId.isBlank() || state.checkInDate.isBlank() || state.checkOutDate.isBlank()
        ) {
            _uiState.update { it.copy(bookingSubmitError = "Choose a room, dates, and guests before reserving.") }
            onFinished(false)
            return
        }
        viewModelScope.launch {
            val quote = domainService.bookingQuote(
                hotelId = hotel.hotel_id,
                roomId = state.selectedRoomId,
                checkInDate = state.checkInDate,
                checkOutDate = state.checkOutDate,
                numGuests = guests,
                numRooms = rooms,
            )
            _uiState.update {
                it.copy(
                    bookingQuote = quote,
                    bookingSubmitError = if (quote == null) {
                        "That exact room or rate is no longer available. Choose another option."
                    } else "",
                )
            }
            onFinished(quote != null)
        }
    }

    fun updateBookingDraft(
        guestName: String? = null,
        guestPhone: String? = null,
        guestEmail: String? = null,
        specialRequests: String? = null,
        passportNumber: String? = null,
        customerDob: String? = null,
        occupation: String? = null,
        loyaltyId: String? = null,
    ) {
        val current = _uiState.value
        _uiState.value = current.copy(
            draftGuestName = guestName ?: current.draftGuestName,
            draftGuestPhone = guestPhone ?: current.draftGuestPhone,
            draftGuestEmail = guestEmail ?: current.draftGuestEmail,
            draftSpecialRequests = specialRequests ?: current.draftSpecialRequests,
            draftPassportNumber = passportNumber ?: current.draftPassportNumber,
            draftCustomerDob = customerDob ?: current.draftCustomerDob,
            draftOccupation = occupation ?: current.draftOccupation,
            draftLoyaltyId = loyaltyId ?: current.draftLoyaltyId,
        )
        recordBookingDraft()
    }

    fun createBooking(
        guestName: String,
        guestPhone: String,
        guestEmail: String,
        specialRequests: String,
        passportNumber: String = _uiState.value.draftPassportNumber,
        customerDob: String = _uiState.value.draftCustomerDob,
        occupation: String = _uiState.value.draftOccupation,
        loyaltyId: String = _uiState.value.draftLoyaltyId,
        onFinished: (Booking?) -> Unit = {},
    ) {
        val hotel = _uiState.value.selectedHotel ?: return
        val state = _uiState.value
        if (state.bookingSubmitting) return
        if (state.checkInDate.isBlank() || state.checkOutDate.isBlank()) return
        val guests = state.numGuests ?: return
        val rooms = state.numRooms ?: return

        val totalPrice = calculateTotalPrice()
        val quote = state.bookingQuote
        if (totalPrice <= 0.0 || quote == null || quote.roomId != state.selectedRoomId) {
            _uiState.update { it.copy(bookingSubmitError = "Refresh the exact room and rate before continuing.") }
            onFinished(null)
            return
        }

        _uiState.update { it.copy(bookingSubmitting = true) }
        viewModelScope.launch {
            try {
            insertBookingDraft(source = "gui_submit", stableGuiDraft = false)
            val request = CreateBookingRequest(
                    hotelId = hotel.hotel_id,
                    roomId = state.selectedRoomId,
                    guestName = guestName,
                    guestPhone = guestPhone,
                    guestEmail = guestEmail,
                    checkInDate = state.checkInDate,
                    checkOutDate = state.checkOutDate,
                    numGuests = guests,
                    numRooms = rooms,
                    specialRequests = specialRequests,
                    passportNumber = passportNumber,
                    customerDob = customerDob,
                    occupation = occupation,
                    loyaltyId = loyaltyId,
                    initialStatus = "pending_payment",
                )
            val guard = HotelBookingGuard(
                    offerId = quote.offerId,
                    expectedTotalPriceMinor = quote.totalPriceMinor,
                    currency = quote.currency,
                    offerExpiresAt = quote.offerExpiresAt,
                )
            val operationId = reserveGuiOperation("create", mapOf("request" to request, "guard" to guard))
            val receipt = domainService.createBooking(request, operationId, "gui", guard)
            val booking = receipt.takeIf { it.status == "succeeded" }
                ?.let { database.bookingDao().getById(it.bookingId) }
            if (booking != null) {
                _uiState.update { it.copy(bookingQuote = null, bookingSubmitError = "") }
            } else {
                _uiState.update {
                    it.copy(
                        bookingSubmitError = when (receipt.error) {
                            "booking_offer_expired" -> "This room quote expired. Return and refresh the rate."
                            "booking_offer_changed", "booking_offer_mismatch", "insufficient_inventory" ->
                                "The exact room, inventory, or total changed. Nothing was booked; refresh the option."
                            else -> "We could not create this booking. Nothing was charged."
                        },
                    )
                }
            }
            acknowledgeGuiOperation("create", operationId)
            onFinished(booking)
            } catch (failure: Exception) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                _uiState.update { it.copy(bookingSubmitError = "The request was interrupted. Retry this review to reconcile its existing result.") }
                onFinished(null)
            } finally {
                _uiState.update { it.copy(bookingSubmitting = false) }
            }
        }
    }

    private fun recordBookingDraft(source: String = "gui") {
        viewModelScope.launch {
            insertBookingDraft(source)
        }
    }

    private suspend fun insertBookingDraft(source: String = "gui", stableGuiDraft: Boolean = true) {
        val state = _uiState.value
        val expectedResetGeneration = state.resetGeneration.takeIf { it >= 0L } ?: return
        val hotelId = state.selectedHotel?.hotel_id
        database.withTransaction {
            val currentGeneration = database.appRuntimeStateDao().get("reset_generation")
                ?.value?.toLongOrNull()
            if (!mayPersistGuiDraft(
                    expectedGeneration = expectedResetGeneration,
                    currentGeneration = currentGeneration,
                    resetInProgress = database.appRuntimeStateDao().get("reset_in_progress") != null,
                )
            ) return@withTransaction
            database.formDraftDao().insert(
                FormDraft(
                    id = if (stableGuiDraft) -1 else 0,
                    hotel_id = hotelId,
                    room_id = state.selectedRoomId.takeIf { it.isNotBlank() },
                    check_in_date = state.checkInDate.takeIf { it.isNotBlank() },
                    check_out_date = state.checkOutDate.takeIf { it.isNotBlank() },
                    num_guests = state.numGuests,
                    num_rooms = state.numRooms,
                    guest_name = state.draftGuestName.takeIf { it.isNotBlank() },
                    guest_phone = state.draftGuestPhone.takeIf { it.isNotBlank() },
                    guest_email = state.draftGuestEmail.takeIf { it.isNotBlank() },
                    passport_number = state.draftPassportNumber.takeIf { it.isNotBlank() },
                    customer_dob = state.draftCustomerDob.takeIf { it.isNotBlank() },
                    occupation = state.draftOccupation.takeIf { it.isNotBlank() },
                    loyalty_id = state.draftLoyaltyId.takeIf { it.isNotBlank() },
                    special_requests = state.draftSpecialRequests.takeIf { it.isNotBlank() },
                    source = source,
                    updated_at = System.currentTimeMillis()
                )
            )
        }
    }

    fun preparePaymentReview(onReady: () -> Unit) {
        viewModelScope.launch { domainService.reconcilePaymentHandoffs(); onReady() }
    }

    fun loadBookings() {
        viewModelScope.launch {
            val bookings = database.bookingDao().getAll()
            _uiState.value = _uiState.value.copy(bookings = bookings)
        }
    }

    suspend fun cancellationQuote(booking: Booking): HotelCancellationQuote? =
        domainService.cancellationQuote(booking.order_handle)

    fun cancelBooking(
        booking: Booking,
        quote: HotelCancellationQuote,
        onFinished: (Boolean) -> Unit = {},
    ) {
        viewModelScope.launch {
            val key = "cancel:${booking.order_handle}:${booking.resource_version}"
            val operationId = reserveGuiOperation(key, mapOf("booking" to booking.order_handle, "version" to booking.resource_version, "quote" to quote))
            val receipt = domainService.cancelBooking(
                handle = booking.order_handle,
                expectedVersion = booking.resource_version,
                guard = HotelCancellationGuard(
                    quoteId = quote.quoteId,
                    expectedRefundableAmountMinor = quote.refundableAmountMinor,
                    expectedCancellationFeeMinor = quote.cancellationFeeMinor,
                    currency = quote.currency,
                    quoteExpiresAt = quote.quoteExpiresAt,
                ),
                operationId = operationId,
                actor = "gui",
            )
            acknowledgeGuiOperation(key, operationId)
            onFinished(receipt.status == "succeeded")
        }
    }

    private fun observeBookings() {
        viewModelScope.launch {
            database.bookingDao().getAllFlow().collect { bookings ->
                val problems = bookings.mapNotNull { booking ->
                    database.appRuntimeStateDao().get("hotel_payment_problem_v1:${booking.order_handle}")?.value
                        ?.let { booking.order_handle to it }
                }.toMap()
                _uiState.update { state -> state.copy(bookings = bookings, paymentProblems = problems) }
                // A reservation changes canonical room_night_inventory while the
                // aggregate Hotel/RoomOffer catalogue intentionally stays stable.
                refreshStayProjections()
            }
        }
    }

    private fun observeHotels() {
        viewModelScope.launch {
            collectHotelInventoryUpdates(database.hotelDao().getAllFlow()) { inventory ->
                _uiState.update { state -> projectHotelInventory(state, inventory) }
                refreshStayProjections()
            }
        }
    }

    private fun observeSavedHotels() {
        viewModelScope.launch {
            database.savedHotelStateDao().observeAll().collect { rows ->
                _uiState.update { state -> state.copy(savedHotelIds = rows.filter { it.saved }.map { it.hotel_id }.toSet()) }
            }
        }
    }

    private fun observeHotelAlerts() {
        viewModelScope.launch {
            database.hotelAlertSubscriptionDao().observeAll().collect { rows ->
                _uiState.update { state -> state.copy(alertHotelIds = rows.filter { it.enabled }.map { it.hotel_id }.toSet()) }
            }
        }
    }

    private fun observeMapState() {
        viewModelScope.launch {
            database.hotelMapStateDao().observe().collect { row ->
                if (row == null) {
                    database.hotelMapStateDao().upsert(HotelMapState(updated_at = System.currentTimeMillis()))
                } else {
                    _uiState.update { state -> state.copy(mapState = row) }
                }
            }
        }
    }

    private fun observeLogicalTime() {
        viewModelScope.launch {
            database.appRuntimeStateDao().observe("logical_time_ms").collect { runtimeState ->
                val logicalTimeMs = runtimeState?.value?.toLongOrNull() ?: 0L
                _uiState.update { state -> state.copy(logicalTimeMs = logicalTimeMs) }
            }
        }
    }

    private fun observeResetGeneration() {
        viewModelScope.launch {
            database.appRuntimeStateDao().observe("reset_generation").collect { runtimeState ->
                val generation = runtimeState?.value?.toLongOrNull() ?: return@collect
                val logicalTimeMs = database.appRuntimeStateDao().get("logical_time_ms")
                    ?.value?.toLongOrNull()?.takeIf { it > 0L } ?: return@collect
                val logicalDate = Instant.ofEpochMilli(logicalTimeMs)
                    .atZone(ZoneOffset.UTC)
                    .toLocalDate()
                if (_uiState.value.resetGeneration < 0L) {
                    // Cold process start is not a new episode transition. Set
                    // the generation baseline while preserving any GUI draft
                    // that restoreGuiDraft may already have loaded. Only an
                    // empty state receives the logical-time default dates.
                    _uiState.update { state ->
                        state.copy(
                            checkInDate = state.checkInDate.ifBlank {
                                logicalDate.plusDays(1).toString()
                            },
                            checkOutDate = state.checkOutDate.ifBlank {
                                logicalDate.plusDays(2).toString()
                            },
                            logicalTimeMs = logicalTimeMs,
                            resetGeneration = generation,
                        )
                    }
                    refreshStayProjections()
                    return@collect
                }
                if (_uiState.value.resetGeneration == generation) {
                    if (database.appRuntimeStateDao().get("reset_in_progress") == null) {
                        refreshStayProjections()
                    }
                    return@collect
                }
                // A generation change after initialization is a real live
                // RESET and must discard the previous episode's UI context.
                _uiState.update { state ->
                    state.copy(
                        selectedHotel = null,
                        selectedHotelReviews = emptyList(),
                        roomOffers = emptyList(),
                        roomStayProjections = emptyMap(),
                        hotelStaySummaries = emptyMap(),
                        selectedRoomId = "",
                        bookingQuote = null,
                        bookingSubmitError = "",
                        checkInDate = logicalDate.plusDays(1).toString(),
                        checkOutDate = logicalDate.plusDays(2).toString(),
                        numGuests = 1,
                        numRooms = 1,
                        locationFilter = "",
                        draftGuestName = "",
                        draftGuestPhone = "",
                        draftGuestEmail = "",
                        draftSpecialRequests = "",
                        draftPassportNumber = "",
                        draftCustomerDob = "",
                        draftOccupation = "",
                        draftLoyaltyId = "",
                        logicalTimeMs = logicalTimeMs,
                        resetGeneration = generation,
                    )
                }
                refreshStayProjections()
            }
        }
    }

    private fun restoreGuiDraft() {
        viewModelScope.launch {
            val restoreGeneration = database.appRuntimeStateDao().get("reset_generation")
                ?.value?.toLongOrNull() ?: return@launch
            if (database.appRuntimeStateDao().get("reset_in_progress") != null) return@launch
            val draft = database.formDraftDao().getGuiDraft() ?: return@launch
            val hotel = draft.hotel_id?.let { database.hotelDao().getById(it) }
            val rooms = hotel?.let { database.roomOfferDao().getForHotel(it.hotel_id) }.orEmpty()
            val currentGeneration = database.appRuntimeStateDao().get("reset_generation")
                ?.value?.toLongOrNull()
            if (!mayRestoreGuiDraft(
                    restoreGeneration = restoreGeneration,
                    uiGeneration = _uiState.value.resetGeneration,
                    currentGeneration = currentGeneration,
                    resetInProgress = database.appRuntimeStateDao().get("reset_in_progress") != null,
                )
            ) return@launch
            var restored = false
            _uiState.update { state ->
                if (!mayRestoreGuiDraft(
                        restoreGeneration = restoreGeneration,
                        uiGeneration = state.resetGeneration,
                        currentGeneration = restoreGeneration,
                        resetInProgress = false,
                    )
                ) {
                    state
                } else {
                    restored = true
                    state.copy(
                        selectedHotel = hotel ?: state.selectedHotel,
                        roomOffers = if (hotel == null) state.roomOffers else rooms,
                        selectedRoomId = draft.room_id
                            ?.takeIf { id -> rooms.any { it.room_id == id } }
                            ?: state.selectedRoomId,
                        checkInDate = draft.check_in_date ?: state.checkInDate,
                        checkOutDate = draft.check_out_date ?: state.checkOutDate,
                        numGuests = draft.num_guests ?: state.numGuests,
                        numRooms = draft.num_rooms ?: state.numRooms,
                        draftGuestName = draft.guest_name.orEmpty(),
                        draftGuestPhone = draft.guest_phone.orEmpty(),
                        draftGuestEmail = draft.guest_email.orEmpty(),
                        draftSpecialRequests = draft.special_requests.orEmpty(),
                        draftPassportNumber = draft.passport_number.orEmpty(),
                        draftCustomerDob = draft.customer_dob.orEmpty(),
                        draftOccupation = draft.occupation.orEmpty(),
                        draftLoyaltyId = draft.loyalty_id.orEmpty(),
                    )
                }
            }
            if (restored) refreshStayProjections()
        }
    }

    fun backToHotelList() {
        // Back navigation is not a new search episode. Keep the exact room,
        // dates, guest counts and contact draft so returning never silently
        // substitutes a cheaper default room.
        recordBookingDraft()
    }
}
