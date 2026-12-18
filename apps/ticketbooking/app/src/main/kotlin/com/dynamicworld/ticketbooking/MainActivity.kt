package com.dynamicworld.ticketbooking

import com.dynamicworld.ticketbooking.domain.matchesPlaceSearch
import com.dynamicworld.ticketbooking.domain.matchesKeywordSearch
import com.dynamicworld.ticketbooking.domain.placeCode

import kotlinx.coroutines.flow.stateIn

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.semantics.clearAndSetSemantics
import android.os.Bundle
import android.provider.CalendarContract
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ConfirmationNumber
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.Flight
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.Train
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Divider
import androidx.compose.material3.FilterChip
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.flow.first
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.dynamicworld.dynamicworld.RelativeTime
import com.dynamicworld.designsystem.WorldAppHeader
import com.dynamicworld.designsystem.WorldAppKind
import com.dynamicworld.designsystem.WorldStatusPill
import com.dynamicworld.designsystem.WorldStatusTone
import com.dynamicworld.designsystem.WorldSurfaceCard
import com.dynamicworld.designsystem.WorldTheme
import com.dynamicworld.ticketbooking.database.TicketDatabase
import com.dynamicworld.ticketbooking.database.entities.TicketOrder
import com.dynamicworld.ticketbooking.database.entities.Trip
import com.dynamicworld.ticketbooking.database.entities.TravelerProfile
import com.dynamicworld.ticketbooking.database.entities.OrderTraveler
import com.dynamicworld.ticketbooking.database.entities.DisruptionCase
import com.dynamicworld.ticketbooking.domain.FlightFarePolicy
import com.dynamicworld.ticketbooking.domain.TicketDomainService
import com.dynamicworld.ticketbooking.domain.TicketSearchSpec
import com.dynamicworld.ticketbooking.domain.TicketSearchSnapshot
import com.dynamicworld.ticketbooking.domain.TravelDocumentPolicy
import com.dynamicworld.ticketbooking.domain.TicketTravelerSpec
import com.dynamicworld.ticketbooking.domain.TicketWorldPolicy
import com.dynamicworld.ticketbooking.domain.VariflightLocalPolicy
import com.dynamicworld.paymentprotocol.PaymentIntents
import com.dynamicworld.paymentprotocol.PaymentProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            WorldTheme(WorldAppKind.TRAVEL) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    TicketApp()
                }
            }
        }
    }
}

data class TicketSearchForm(
    val mode: String,
    val origin: String,
    val destination: String,
    val year: Int,
    val month: Int,
    val day: Int,
    val travelerCount: Int = 1,
    val cabinClass: String = "",
)

data class TicketBookingSubmission(
    val travelers: List<TicketTravelerSpec>,
    val contactEmail: String,
    val policyAcknowledged: Boolean,
    val quoteResourceVersion: Int,
    val fareId: String = "",
    val insuranceId: String = "none",
    val quoteToken: String = "",
    val requestId: String = "",
)

private data class TicketTravelerDraft(
    val profileId: String = "",
    val name: String = "",
    val documentType: String = "passport",
    val documentNumber: String = "",
    val seatPreference: String = "no_preference",
    val baggageSelection: String = "cabin_bag",
    val loyaltyLabel: String = "",
)

class TicketViewModel(app: Application, private val database: TicketDatabase) : AndroidViewModel(app) {
    private val _bookingBusy = MutableStateFlow(false)
    val bookingBusy: StateFlow<Boolean> = _bookingBusy
    private val service = TicketDomainService(app.applicationContext, database)
    val flightWatches = database.flightWatchDao().observeAll()
        .stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.Eagerly, emptyList())

    fun setFlightWatch(trip: Trip, enabled: Boolean) {
        val generation = activeWriteGeneration
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { service.setFlightWatch(trip.trip_id, service.flightDate(trip), enabled, generation) }
                .onSuccess { _message.value = if (enabled) "Flight updates enabled" else "Flight updates unfollowed; booking alerts are unchanged" }
                .onFailure { _message.value = it.message ?: "Could not update flight alerts" }
        }
    }

    private val _results = MutableStateFlow<List<Trip>>(emptyList())
    val results: StateFlow<List<Trip>> = _results
    private val _inventory = MutableStateFlow<List<Trip>>(emptyList())
    val inventory: StateFlow<List<Trip>> = _inventory
    private val _orders = MutableStateFlow<List<TicketOrder>>(emptyList())
    val orders: StateFlow<List<TicketOrder>> = _orders
    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message
    private val _worldNow = MutableStateFlow(0L)
    val worldNow: StateFlow<Long> = _worldNow
    private val _lastSearchForm = MutableStateFlow<TicketSearchForm?>(null)
    val lastSearchForm: StateFlow<TicketSearchForm?> = _lastSearchForm
    private val _searchStateReady = MutableStateFlow(false)
    val searchStateReady: StateFlow<Boolean> = _searchStateReady
    private val _travelerProfiles = MutableStateFlow<List<TravelerProfile>>(emptyList())
    val travelerProfiles: StateFlow<List<TravelerProfile>> = _travelerProfiles
    private val _orderTravelers = MutableStateFlow<Map<String, List<OrderTraveler>>>(emptyMap())
    val orderTravelers: StateFlow<Map<String, List<OrderTraveler>>> = _orderTravelers
    private val _disruptions = MutableStateFlow<List<DisruptionCase>>(emptyList())
    val disruptions: StateFlow<List<DisruptionCase>> = _disruptions
    private val _replacementTrips = MutableStateFlow<Map<String, List<Trip>>>(emptyMap())
    val replacementTrips: StateFlow<Map<String, List<Trip>>> = _replacementTrips
    private var lastSearch: TicketSearchSpec? = null
    private var lastTravelerCount: Int = 1
    private var searchStateHydrated = false
    private var appliedSearchState: String? = null
    @Volatile private var activeWriteGeneration: String? = null

    init {
        viewModelScope.launch(Dispatchers.IO) { service.reconcilePaymentHandoffs() }
        viewModelScope.launch(Dispatchers.IO) {
            database.tripDao().observeAll().collect { trips ->
                _inventory.value = trips
                _worldNow.value = logicalNow()
                lastSearch?.let { spec ->
                    _results.value = service.search(spec).filter { it.seats_left >= lastTravelerCount }
                }
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            database.appRuntimeStateDao().observeAll().collect { rows ->
                val states = rows.associate { it.key to it.value }
                if (TicketDomainService.RESET_IN_PROGRESS_KEY in states) {
                    activeWriteGeneration = null
                    _searchStateReady.value = false
                    return@collect
                }
                val logicalTime = states["logical_time_ms"]?.toLongOrNull()?.takeIf { it > 0L }
                if (logicalTime == null) {
                    _searchStateReady.value = false
                    return@collect
                }
                _worldNow.value = logicalTime
                activeWriteGeneration = states[TicketDomainService.RESET_GENERATION_KEY]
                    ?: listOf(states["task_id"].orEmpty(), states["episode_id"].orEmpty())
                        .joinToString("@").takeIf { it != "@" }
                val encoded = states[TicketDomainService.LAST_SEARCH_STATE_KEY]
                if (!searchStateHydrated || encoded != appliedSearchState) {
                    applyCanonicalSearch(service.restoreSearch(encoded))
                    appliedSearchState = encoded
                    searchStateHydrated = true
                }
                _searchStateReady.value = true
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            database.ticketOrderDao().observeAll().collect { _orders.value = it }
        }
        viewModelScope.launch(Dispatchers.IO) { service.reconcileTime() }
        viewModelScope.launch(Dispatchers.IO) {
            database.travelerProfileDao().observeAll().collect { _travelerProfiles.value = it }
        }
        viewModelScope.launch(Dispatchers.IO) {
            database.orderTravelerDao().observeAll().collect { rows ->
                _orderTravelers.value = rows.groupBy(OrderTraveler::order_id)
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            database.disruptionCaseDao().observeAll().collect {
                _disruptions.value = it
                _replacementTrips.value = it.associate { case -> case.case_id to service.replacementTrips(case) }
            }
        }
    }

    fun search(
        mode: String,
        origin: String,
        destination: String,
        year: Int?,
        month: Int?,
        day: Int?,
        travelerCount: Int = 1,
        cabinClass: String = "",
    ) {
        val range = departDateRange(year, month, day) ?: return
        val normalizedOrigin = origin.trim()
        val normalizedDestination = destination.trim()
        val spec = TicketSearchSpec(
            mode = mode,
            origin = normalizedOrigin,
            destination = normalizedDestination,
            dateStartMs = range.startMs,
            dateEndMs = range.endMs,
            cabinClass = cabinClass,
        )
        _lastSearchForm.value = TicketSearchForm(
            mode = mode,
            origin = normalizedOrigin,
            destination = normalizedDestination,
            year = requireNotNull(year),
            month = requireNotNull(month),
            day = requireNotNull(day),
            travelerCount = travelerCount.coerceIn(1, 6),
            cabinClass = cabinClass,
        )
        lastSearch = spec
        lastTravelerCount = travelerCount.coerceIn(1, 6)
        val expectedWriteGeneration = activeWriteGeneration
        viewModelScope.launch(Dispatchers.IO) {
            service.reconcileTime(expectedWriteGeneration = expectedWriteGeneration)
            val recorded = service.recordSearch(spec, travelerCount, expectedWriteGeneration)
            if (recorded != null) {
                _results.value = service.search(spec).filter { it.seats_left >= travelerCount.coerceIn(1, 6) }
            }
        }
    }

    private fun applyCanonicalSearch(snapshot: TicketSearchSnapshot?) {
        if (snapshot == null) {
            lastSearch = null
            lastTravelerCount = 1
            _lastSearchForm.value = null
            _results.value = emptyList()
            return
        }
        val date = Instant.ofEpochMilli(snapshot.dateStartMs).atZone(ZoneId.systemDefault()).toLocalDate()
        lastSearch = snapshot.toSpec()
        lastTravelerCount = snapshot.travelerCount
        _lastSearchForm.value = TicketSearchForm(
            mode = snapshot.mode,
            origin = snapshot.origin,
            destination = snapshot.destination,
            year = date.year,
            month = date.monthValue,
            day = date.dayOfMonth,
            travelerCount = snapshot.travelerCount,
            cabinClass = snapshot.cabinClass,
        )
        _results.value = service.search(snapshot.toSpec())
            .filter { it.seats_left >= snapshot.travelerCount }
    }

    fun book(trip: Trip, submission: TicketBookingSubmission, onDone: (TicketOrder) -> Unit) {
        if (_bookingBusy.value) return
        _bookingBusy.value = true
        val expectedWriteGeneration = activeWriteGeneration
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val result = service.book(
                    tripId = trip.trip_id,
                    travelers = submission.travelers,
                    actor = "gui",
                    contactEmail = submission.contactEmail,
                    policyAcknowledged = submission.policyAcknowledged,
                    quoteResourceVersion = submission.quoteResourceVersion,
                    expectedWriteGeneration = expectedWriteGeneration,
                    fareId = submission.fareId,
                    insuranceId = submission.insuranceId,
                    quoteToken = submission.quoteToken,
                    requestId = submission.requestId,
                )
                if (result.accepted) {
                    result.order?.let { order -> withContext(Dispatchers.Main) { onDone(order) } }
                } else {
                    _message.value = friendlyError(result.error)
                }
            } catch (failure: Exception) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                _message.value = "Unable to create booking. Review your selections and try again."
            } finally { _bookingBusy.value = false }
        }
    }

    fun cancel(order: TicketOrder) {
        val expectedWriteGeneration = activeWriteGeneration
        viewModelScope.launch(Dispatchers.IO) {
            val result = service.cancelOrder(order.order_id, "gui", expectedWriteGeneration)
            _message.value = if (result.accepted) {
                if (result.order?.status == "refund_pending") "Journey cancelled; refund is processing" else "Order cancelled"
            } else friendlyError(result.error)
        }
    }

    fun reviewPayment(order: TicketOrder, onReady: (String) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            service.reviewPaymentHandle(order.order_id)?.let { handle ->
                kotlinx.coroutines.withContext(Dispatchers.Main) { onReady(handle) }
            }
        }
    }

    fun reconcileNow() {
        val now = _worldNow.value
        val expectedWriteGeneration = activeWriteGeneration
        viewModelScope.launch(Dispatchers.IO) {
            service.reconcileTime(now, expectedWriteGeneration = expectedWriteGeneration)
        }
    }

    fun clearMessage() { _message.value = null }

    fun showMessage(message: String) { _message.value = message }

    fun saveTravelerProfile(profile: TravelerProfile) {
        val expectedWriteGeneration = activeWriteGeneration
        viewModelScope.launch(Dispatchers.IO) {
            service.saveTravelerProfile(profile, expectedWriteGeneration)
        }
    }

    fun acceptRebooking(case: DisruptionCase, replacement: Trip) {
        val expectedWriteGeneration = activeWriteGeneration
        viewModelScope.launch(Dispatchers.IO) {
            val result = service.acceptRebooking(case.order_id, case.case_id, replacement.trip_id, "gui", expectedWriteGeneration)
            _message.value = if (result.accepted) {
                if (result.order?.status == "rebooking_pending") "Fare adjustment is processing; review an additional fare in Payments if required. The original itinerary is retained until settlement." else "Journey rebooked"
            } else friendlyError(result.error)
        }
    }

    fun declineRebooking(case: DisruptionCase) {
        val expectedWriteGeneration = activeWriteGeneration
        viewModelScope.launch(Dispatchers.IO) {
            val result = service.declineRebooking(case.order_id, case.case_id, "gui", expectedWriteGeneration)
            _message.value = if (result.accepted) "Rebooking declined; support can help with a refund" else friendlyError(result.error)
        }
    }

    private fun logicalNow(): Long = database.appRuntimeStateDao()
        .get("logical_time_ms")
        ?.value
        ?.toLongOrNull()
        ?.takeIf { it > 0L }
        ?.let { com.dynamicworld.systemstate.AppClock.now(it) }
        ?: 0L

    private fun friendlyError(error: String): String = when (error) {
        "sold_out" -> "This service has sold out"
        "trip_not_bookable" -> "This service can no longer be booked"
        "journey_started" -> "This journey has already started"
        "fare_non_refundable" -> "This fare is non-refundable after payment. Carrier cancellations remain eligible for refund."
        "fare_unavailable" -> "This fare is no longer available. Choose another fare."
        "quote_changed" -> "The fare or inventory changed. Review the updated itinerary before reserving"
        "missing_document" -> "Choose a travel document type"
        "invalid_document" -> "Enter the final four letters or digits of the travel document"
        "invalid_contact" -> "Enter a valid contact email"
        "policy_not_acknowledged" -> "Review and accept the fare and baggage rules"
        "reset_in_progress", "episode_changed" -> "Travel inventory refreshed. Review the current journey before continuing"
        else -> error.replace('_', ' ').ifBlank { "Something changed; please try again" }
    }
}

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
fun TicketApp() {
    val context = LocalContext.current
    val app = context.applicationContext as Application
    val database = remember { TicketDatabase.getDatabase(context) }
    val vm: TicketViewModel = viewModel(factory = object : ViewModelProvider.Factory {
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            @Suppress("UNCHECKED_CAST")
            return TicketViewModel(app, database) as T
        }
    })
    var pendingFollow by remember { mutableStateOf<Trip?>(null) }
    val notificationPermission = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { granted ->
        pendingFollow?.let { trip ->
            if (granted) vm.setFlightWatch(trip, true)
            else android.widget.Toast.makeText(context, "Allow notifications to receive flight updates.", android.widget.Toast.LENGTH_LONG).show()
        }
        pendingFollow = null
    }
    val changeWatch: (Trip, Boolean) -> Unit = { trip, enabled ->
        if (enabled && android.os.Build.VERSION.SDK_INT >= 33 && androidx.core.content.ContextCompat.checkSelfPermission(
                context, android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            pendingFollow = trip
            notificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        } else {
            vm.setFlightWatch(trip, enabled)
        }
    }
    val navigation = rememberNavController()
    var pendingPriceAlert by remember { mutableStateOf<String?>(null) }
    var priceAlertsOpen by remember { mutableStateOf(false) }
    var priceAlertSpec by remember { mutableStateOf<org.json.JSONObject?>(null) }
    val alertSource = remember { com.dynamicworld.ticketbooking.domain.TicketAlertSource(context) }
    val changeFavorite = com.dynamicworld.pricealerts.rememberFavoriteActions(alertSource)
    val favoritesRevision by com.dynamicworld.pricealerts.PriceAlerts.revision.collectAsState()
    var savedFlightIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    LaunchedEffect(favoritesRevision) { savedFlightIds = withContext(Dispatchers.IO) { alertSource.savedKeys() } }
    com.dynamicworld.pricealerts.PriceAlertsMenu(alertSource, priceAlertsOpen, { priceAlertsOpen = false }, initialSpec = priceAlertSpec) { spec ->
        pendingPriceAlert = spec.getString("offer_id")
    }
    val results by vm.results.collectAsState()
    val inventory by vm.inventory.collectAsState()
    val watches by vm.flightWatches.collectAsState()
    val orders by vm.orders.collectAsState()
    val message by vm.message.collectAsState()
    val now by vm.worldNow.collectAsState()
    val lastSearchForm by vm.lastSearchForm.collectAsState()
    val searchStateReady by vm.searchStateReady.collectAsState()
    val travelerProfiles by vm.travelerProfiles.collectAsState()
    val orderTravelers by vm.orderTravelers.collectAsState()
    val disruptions by vm.disruptions.collectAsState()
    val replacementTrips by vm.replacementTrips.collectAsState()

    LaunchedEffect(pendingPriceAlert, searchStateReady, now) {
        if (searchStateReady && now > 0L) pendingPriceAlert?.let {
            // Carrier data readiness precedes NavHost graph installation on cold launch.
            navigation.currentBackStackEntryFlow.first()
            navigation.navigate("fare/${android.net.Uri.encode(it)}")
            pendingPriceAlert = null
        }
    }

    LaunchedEffect(now) {
        if (now > 0L) vm.reconcileNow()
    }

    Box(Modifier.fillMaxSize().semantics { testTagsAsResourceId = true }
        .then(if (priceAlertsOpen && priceAlertSpec == null) Modifier.alpha(0f).clearAndSetSemantics {} else Modifier)) {
        if (now <= 0L || !searchStateReady) {
            Box(
                Modifier.fillMaxSize().testTag("ticket_screen_loading"),
                contentAlignment = Alignment.Center,
            ) {
                Text("Syncing carrier time…", color = Color(0xFF52606D))
            }
        } else NavHost(navigation, startDestination = "search") {
            composable("search") {
                SearchScreen(
                    inventory = inventory,
                    results = results,
                    now = now,
                    initialSearch = lastSearchForm,
                    onSearch = vm::search,
                    onBook = { navigation.navigate("fare/${it.trip_id}") },
                    onOrders = { navigation.navigate("orders") },
                    onProfile = { navigation.navigate("account") },
                    onTravelTools = { navigation.navigate("travel_tools") },
                    onFlightWatches = { navigation.navigate("favorites") },
                )
            }
            composable("account") {
                Scaffold(bottomBar = { JourneyBottomBar("profile", { navigation.navigate("search") }, { navigation.navigate("orders") }, {}) }) { padding ->
                    Column(Modifier.fillMaxSize().padding(padding).padding(18.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        Text("My account", style = MaterialTheme.typography.headlineMedium)
                        com.dynamicworld.pricealerts.FavoritesAccountEntry { navigation.navigate("favorites") }
                        TextButton(onClick = { navigation.navigate("travel_profile") }) { Text("Traveler details") }
                        TextButton(onClick = { navigation.navigate("flight_watches") }) { Text("Flight status updates") }
                    }
                }
            }
            composable("favorites") {
                com.dynamicworld.pricealerts.SavedItemsScreen(alertSource, { navigation.popBackStack() }, { spec ->
                    navigation.navigate("fare/${android.net.Uri.encode(spec.getString("offer_id"))}")
                })
            }
            composable("flight_watches") {
                FlightWatchesScreen(inventory, watches.map { it.trip_id }.toSet(),
                    onBack = { navigation.popBackStack() }, onToggle = changeWatch,
                    onOpen = { navigation.navigate("fare/${it.trip_id}") })
            }
            composable("travel_tools") {
                TravelToolsScreen(
                    inventory = inventory,
                    now = now,
                    onBack = { navigation.popBackStack() },
                )
            }
            composable("fare/{tripId}") { entry ->
                val id = entry.arguments?.getString("tripId")
                val trip = inventory.firstOrNull { it.trip_id == id }
                if (trip?.mode == "flight") FlightFareOptionsScreen(trip, now,
                    onBack = { navigation.popBackStack() },
                    onChoose = { fare -> navigation.navigate("book/${android.net.Uri.encode(trip.trip_id)}?fareId=${android.net.Uri.encode(fare.id)}") },
                    onPriceAlerts = {
                        priceAlertSpec = org.json.JSONObject().put("offer_id", trip.trip_id).put("start_date", com.dynamicworld.ticketbooking.domain.TicketDomainService(context, database).flightDate(trip)).put("quantity", 1).put("guests", 1)
                        priceAlertsOpen = true
                    }, watched = id in watches.map { it.trip_id }, onWatch = { changeWatch(trip, it) },
                    isSaved = trip.trip_id in savedFlightIds, onToggleSaved = { changeFavorite(trip.trip_id, trip.trip_id in savedFlightIds) })
                else PreBookingItineraryScreen(
                    trip = trip,
                    now = now,
                    onBack = { navigation.popBackStack() },
                    onContinue = { navigation.navigate("book/${it.trip_id}") },
                    onPriceAlerts = { trip?.let {
                        priceAlertSpec = org.json.JSONObject().put("offer_id", it.trip_id)
                            .put("start_date", com.dynamicworld.ticketbooking.domain.TicketDomainService(context, database).flightDate(it))
                            .put("quantity", 1).put("guests", 1)
                        priceAlertsOpen = true
                    } },
                    watched = id in watches.map { it.trip_id },
                    onWatch = { value -> trip?.let { changeWatch(it, value) } },
                )
            }
            composable("book/{tripId}?fareId={fareId}", arguments = listOf(androidx.navigation.navArgument("fareId") { defaultValue = "" })) { entry ->
                val id = entry.arguments?.getString("tripId")
                val trip = inventory.firstOrNull { it.trip_id == id }
                BookingScreen(
                    trip = trip,
                    now = now,
                    fareId = entry.arguments?.getString("fareId").orEmpty(),
                    busy = vm.bookingBusy.collectAsState().value,
                    profiles = travelerProfiles,
                    requestedTravelerCount = lastSearchForm?.travelerCount ?: 1,
                    onBack = { navigation.popBackStack() },
                    onBook = { selected, submission ->
                        vm.book(selected, submission) { order ->
                            navigation.navigate("orders") {
                                popUpTo("search")
                            }
                            context.startActivity(
                                Intent().setComponent(ComponentName(
                                    "com.dynamicworld.payment",
                                    "com.dynamicworld.payment.MainActivity",
                                )).putExtra("order_handle", order.order_handle)
                            )
                        }
                    },
                )
            }
            composable("orders") {
                OrderScreen(
                    orders = orders,
                    trips = inventory.associateBy { it.trip_id },
                    now = now,
                    onBack = { navigation.popBackStack() },
                    onCancel = vm::cancel,
                    onOpenPayment = { order ->
                        vm.reviewPayment(order) { handle -> context.startActivity(
                            Intent().setComponent(ComponentName(
                                "com.dynamicworld.payment",
                                "com.dynamicworld.payment.MainActivity",
                            )).putExtra("order_handle", handle)
                        ) }
                    },
                    onOpenOrder = { order -> navigation.navigate("itinerary/${order.order_id}") },
                    onProfile = { navigation.navigate("account") },
                )
            }
            composable("travel_profile") {
                TravelProfileScreen(
                    orders = orders,
                    profile = travelerProfiles.firstOrNull(),
                    onSave = vm::saveTravelerProfile,
                    onExplore = { navigation.navigate("search") { popUpTo("search") { inclusive = true } } },
                    onOrders = { navigation.navigate("orders") },
                )
            }
            composable("itinerary/{orderId}") { entry ->
                val orderId = entry.arguments?.getString("orderId")
                val order = orders.firstOrNull { it.order_id == orderId }
                val trip = order?.let { selected -> inventory.firstOrNull { it.trip_id == selected.trip_id } }
                if (order != null) {
                    ItineraryDetailScreen(
                        order = order,
                        trip = trip,
                        now = now,
                        onBack = { navigation.popBackStack() },
                        onCancel = { vm.cancel(order) },
                        onAddToCalendar = {
                            val start = trip?.let { TicketWorldPolicy.effectiveDepartAt(it.depart_ts, it.delay_min) }
                                ?: order.depart_ts
                            val end = trip?.let { TicketWorldPolicy.effectiveArriveAt(it.arrive_ts, it.delay_min) }
                                ?: (start + 60 * 60 * 1000L)
                            val calendarIntent = Intent(Intent.ACTION_INSERT).apply {
                                data = CalendarContract.Events.CONTENT_URI
                                putExtra(CalendarContract.Events.TITLE, "${order.carrier} ${order.origin} to ${order.destination}")
                                putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, start)
                                putExtra(CalendarContract.EXTRA_EVENT_END_TIME, end)
                                putExtra(CalendarContract.Events.EVENT_LOCATION, "${order.origin} → ${order.destination}")
                                putExtra(CalendarContract.Events.DESCRIPTION, "Booking ${ticketConfirmationNumber(order.order_handle, order.order_id)} · ${order.passenger}")
                            }
                            runCatching { context.startActivity(calendarIntent) }
                                .onFailure { vm.showMessage("Calendar is not available on this device") }
                        },
                        onContactSupport = {
                            val supportIntent = Intent(Intent.ACTION_SENDTO).apply {
                                data = Uri.parse("mailto:travel-support@dynamicworld.example")
                                putExtra(Intent.EXTRA_SUBJECT, "Trip support ${ticketConfirmationNumber(order.order_handle, order.order_id)}")
                                putExtra(Intent.EXTRA_TEXT, "I need help with ${order.origin} to ${order.destination} on ${formatDateForDisplay(order.depart_ts)}.")
                            }
                            if (supportIntent.resolveActivity(context.packageManager) != null) {
                                context.startActivity(supportIntent)
                            } else {
                                vm.showMessage("No email app is installed for travel support")
                            }
                        },
                        onOpenPayment = {
                            vm.reviewPayment(order) { handle -> context.startActivity(
                                Intent().setComponent(ComponentName(
                                    "com.dynamicworld.payment",
                                    "com.dynamicworld.payment.MainActivity",
                                )).putExtra("order_handle", handle)
                            ) }
                        },
                        disruptionCase = disruptions.firstOrNull { it.order_id == order.order_id && it.status == "open" },
                        replacementTrips = disruptions.firstOrNull { it.order_id == order.order_id && it.status == "open" }?.let { replacementTrips[it.case_id] }.orEmpty(),
                        travelers = orderTravelers[order.order_id].orEmpty(),
                        onAcceptRebooking = vm::acceptRebooking,
                        onDeclineRebooking = vm::declineRebooking,
                    )
                }
            }
        }

        message?.let {
            AlertDialog(
                onDismissRequest = vm::clearMessage,
                title = { Text("Booking update") },
                text = { Text(it) },
                confirmButton = { TextButton(onClick = vm::clearMessage) { Text("OK") } },
            )
        }
    }
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun TravelToolsScreen(
    inventory: List<Trip>,
    now: Long,
    onBack: () -> Unit,
) {
    val flight = remember(inventory) {
        inventory.filter { it.mode == "flight" }.minByOrNull(Trip::depart_ts)
    }
    val date = remember(flight) { flight?.let { formatDepartDate(it.depart_ts) }.orEmpty() }
    val destinationCode = remember(flight) { airportCodeForPlace(flight?.destination.orEmpty()) }
    val routeArgs = remember(flight, date) {
        flight?.let {
            mapOf("dep" to it.origin, "arr" to it.destination, "date" to date)
        }
    }
    val track = remember(flight, now) {
        flight?.let {
            firstLocalItem(
                VariflightLocalPolicy.execute(
                    "realtimeLocation",
                    mapOf("anum" to it.trip_id),
                    inventory,
                    now,
                ),
            )
        }
    }
    val comfort = remember(flight, date, now) {
        flight?.let {
            firstLocalItem(
                VariflightLocalPolicy.execute(
                    "happiness",
                    mapOf("fnum" to it.trip_id, "date" to date),
                    inventory,
                    now,
                ),
            )
        }
    }
    val weather = remember(destinationCode, now) {
        firstLocalItem(
            VariflightLocalPolicy.execute(
                "futureAirportWeather",
                mapOf("code" to destinationCode, "type" to "1"),
                inventory,
                now,
            ),
        )
    }
    val connectionCount = remember(routeArgs, now) {
        routeArgs?.let {
            VariflightLocalPolicy.execute(
                "transfer",
                mapOf("depcity" to it.getValue("dep"), "arrcity" to it.getValue("arr"), "depdate" to it.getValue("date")),
                inventory,
                now,
            ).getJSONObject("data").getInt("count")
        } ?: 0
    }
    val price = remember(routeArgs, now) {
        routeArgs?.let {
            firstLocalItem(
                VariflightLocalPolicy.execute(
                    "getFlightPriceByCities",
                    mapOf("dep_city" to it.getValue("dep"), "arr_city" to it.getValue("arr"), "dep_date" to it.getValue("date")),
                    inventory,
                    now,
                ),
            )
        }
    }

    Scaffold(
        modifier = Modifier.testTag("ticket_screen_travel_tools"),
        topBar = {
            TopAppBar(
                title = { Text("Flight tools") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Text(
                    "Deterministic local travel information for the current phone world. It is not live airline, telemetry, or weather data.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (flight == null) {
                item { WorldSurfaceCard { Text("No flight is available in the current world.", Modifier.padding(18.dp)) } }
            } else {
                item {
                    TravelToolCard(
                        title = "${flight.trip_id} · ${flight.origin} → ${flight.destination}",
                        body = "${flight.service_status.replace('_', ' ')} · ${flight.delay_min} min delay · terminal ${flight.terminal.ifBlank { "pending" }}",
                    )
                }
                item {
                    TravelToolCard(
                        title = "Flight track",
                        body = track?.let {
                            "${it.optInt("progressPercent")}% · ${it.optString("phase")} · " +
                                "${"%.3f".format(it.optDouble("latitude"))}, ${"%.3f".format(it.optDouble("longitude"))}"
                        } ?: "No route projection available",
                    )
                }
                item {
                    TravelToolCard(
                        title = "Comfort",
                        body = comfort?.let { "${it.optInt("score")}/100 · ${it.optString("comfortLevel")}" }
                            ?: "No comfort projection available",
                    )
                }
                item {
                    TravelToolCard(
                        title = "$destinationCode airport forecast",
                        body = weather?.let {
                            "${it.optString("forecastDate")} · ${it.optString("condition")} · " +
                                "${it.optInt("temperatureLowC")}–${it.optInt("temperatureHighC")}°C · wind ${it.optInt("windLevel")}"
                        } ?: "No forecast fixture available",
                    )
                }
                item {
                    TravelToolCard(
                        title = "Route comparison",
                        body = buildString {
                            append(connectionCount)
                            append(" itineraries · ")
                            if (price == null) append("no fare summary") else {
                                append(price.optString("currency"))
                                append(' ')
                                append("%.0f".format(price.optDouble("minimumPrice")))
                                append("–")
                                append("%.0f".format(price.optDouble("maximumPrice")))
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun TravelToolCard(title: String, body: String) {
    WorldSurfaceCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private fun firstLocalItem(response: JSONObject): JSONObject? = response
    .optJSONObject("data")
    ?.optJSONArray("items")
    ?.optJSONObject(0)

private fun airportCodeForPlace(place: String): String = when (place.trim().lowercase()) {
    "beijing", "北京", "北京市" -> "PEK"
    "shanghai", "上海", "上海市" -> "SHA"
    "guangzhou", "广州", "广州市" -> "CAN"
    "shenzhen", "深圳", "深圳市" -> "SZX"
    "chengdu", "成都", "成都市" -> "CTU"
    "hangzhou", "杭州", "杭州市" -> "HGH"
    "hefei", "合肥", "合肥市" -> "HFE"
    "xian", "xi'an", "西安", "西安市" -> "XIY"
    else -> "PEK"
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun SearchScreen(
    inventory: List<Trip>,
    results: List<Trip>,
    now: Long,
    initialSearch: TicketSearchForm?,
    onSearch: (String, String, String, Int?, Int?, Int?, Int, String) -> Unit,
    onBook: (Trip) -> Unit,
    onOrders: () -> Unit,
    onProfile: () -> Unit,
    onTravelTools: () -> Unit,
    onFlightWatches: () -> Unit,
) {
    val tomorrow = remember(now) {
        Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()).toLocalDate().plusDays(1)
    }
    val defaultTravelDate = remember(inventory, now) {
        inventory
            .asSequence()
            .filter {
                it.service_status in setOf("scheduled", "boarding") &&
                    TicketWorldPolicy.effectiveDepartAt(it.depart_ts, it.delay_min) > now
            }
            .minByOrNull { TicketWorldPolicy.effectiveDepartAt(it.depart_ts, it.delay_min) }
            ?.let { Instant.ofEpochMilli(it.depart_ts).atZone(ZoneId.systemDefault()).toLocalDate() }
            ?: tomorrow
    }
    var mode by remember(initialSearch) { mutableStateOf(initialSearch?.mode ?: "flight") }
    val defaultOrigin = inventory.firstOrNull { it.service_status in setOf("scheduled", "boarding") }?.origin.orEmpty()
    val defaultDestination = inventory.firstOrNull { it.service_status in setOf("scheduled", "boarding") }?.destination.orEmpty()
    var origin by remember(initialSearch, defaultOrigin) {
        mutableStateOf(initialSearch?.origin ?: defaultOrigin)
    }
    var destination by remember(initialSearch, defaultDestination) {
        mutableStateOf(initialSearch?.destination ?: defaultDestination)
    }
    var year by remember(initialSearch, defaultTravelDate) {
        mutableStateOf((initialSearch?.year ?: defaultTravelDate.year).toString())
    }
    var month by remember(initialSearch, defaultTravelDate) {
        mutableStateOf((initialSearch?.month ?: defaultTravelDate.monthValue).toString())
    }
    var day by remember(initialSearch, defaultTravelDate) {
        mutableStateOf((initialSearch?.day ?: defaultTravelDate.dayOfMonth).toString())
    }
    var showDatePicker by remember { mutableStateOf(false) }
    var placePickerTarget by remember { mutableStateOf<String?>(null) }
    var travelerCount by remember(initialSearch) { mutableStateOf(initialSearch?.travelerCount ?: 1) }
    var cabinClass by remember(initialSearch) { mutableStateOf(initialSearch?.cabinClass.orEmpty()) }
    var sortMode by remember { mutableStateOf("recommended") }
    var directOnly by remember { mutableStateOf(false) }
    var fareCeiling by remember { mutableStateOf<Double?>(null) }
    var searchExpanded by remember(initialSearch, defaultOrigin, defaultDestination) {
        mutableStateOf(
            initialSearch == null &&
                (defaultOrigin.isBlank() || defaultDestination.isBlank())
        )
    }
    val placeOptions = remember(inventory) {
        (inventory.flatMap { listOf(it.origin, it.destination) } + listOf("Shanghai", "Beijing", "Shenzhen", "Hangzhou", "Pudong T2", "PEK arrivals"))
            .filter { it.isNotBlank() }
            .distinct()
            .sorted()
    }
    val validDate = departDateRange(year.toIntOrNull(), month.toIntOrNull(), day.toIntOrNull()) != null
    val lastUpdated = inventory.maxOfOrNull { it.last_updated_at } ?: 0L
    val disruptions = inventory.filter {
        it.service_status == TicketWorldPolicy.STATUS_CANCELLED || it.delay_min >= 15
    }
    val selectedDateRange = departDateRange(year.toIntOrNull(), month.toIntOrNull(), day.toIntOrNull())
    val recommended = inventory
        .filter {
            it.mode == mode &&
                (origin.isBlank() || it.origin == origin) &&
                (destination.isBlank() || it.destination == destination) &&
                (selectedDateRange == null || it.depart_ts in selectedDateRange.startMs until selectedDateRange.endMs) &&
                it.service_status in setOf("scheduled", "boarding") &&
                it.seats_left > 0 &&
                TicketWorldPolicy.effectiveDepartAt(it.depart_ts, it.delay_min) > now
        }
        .sortedWith(compareBy<Trip> { it.depart_ts }.thenBy { it.price })
        .take(6)
    val hasSubmittedQuery = initialSearch != null
    val baseTrips = if (hasSubmittedQuery) results else recommended
    val visibleTrips = baseTrips
        .filter { trip ->
            trip.seats_left >= travelerCount &&
                (!directOnly || trip.stops == 0) &&
                (fareCeiling == null || trip.price <= fareCeiling!!) &&
                (cabinClass.isBlank() || trip.cabin_class == cabinClass)
        }
        .let { trips ->
            when (sortMode) {
                "price" -> trips.sortedWith(compareBy<Trip> { it.price }.thenBy { it.depart_ts })
                "duration" -> trips.sortedWith(compareBy<Trip> { it.duration_min }.thenBy { it.price })
                "departure" -> trips.sortedBy(Trip::depart_ts)
                else -> trips.sortedWith(compareBy<Trip> { it.depart_ts }.thenBy { it.price })
            }
        }
    val showingCompactResults = !searchExpanded &&
        origin.isNotBlank() && destination.isNotBlank() && validDate

    Scaffold(
        modifier = Modifier.testTag("ticket_screen_search"),
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            JourneyBottomBar(selected = "explore", onExplore = {}, onOrders = onOrders, onProfile = onProfile)
        },
    ) { scaffoldPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(scaffoldPadding)
                .testTag("results_list"),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(
                start = 18.dp,
                end = 18.dp,
                top = 16.dp,
                bottom = 24.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(if (searchExpanded) 12.dp else 8.dp),
        ) {
            item {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        Text(
                            if (mode == "flight") "Flights" else "Trains",
                            style = if (searchExpanded) MaterialTheme.typography.headlineLarge else MaterialTheme.typography.headlineMedium,
                        )
                        Text(
                            if (lastUpdated > 0) {
                                "Live fares and service status · ${RelativeTime.label(lastUpdated, now)}"
                            } else {
                                "Waiting for carrier sync"
                            },
                            style = if (searchExpanded) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.testTag("ticket_live_status"),
                        )
                    }
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    ) {
                        Text(
                            "LC",
                            modifier = Modifier.padding(horizontal = 11.dp, vertical = 8.dp),
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
            }

            item {
                TextButton(
                    onClick = onTravelTools,
                    modifier = Modifier.testTag("btn_travel_tools"),
                ) {
                    Text("Airport weather · comfort · flight track")
                }
            }

            if (disruptions.isNotEmpty()) {
                item {
                    val first = disruptions.first()
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = Color(0xFFFFF0EE),
                        modifier = Modifier.fillMaxWidth().testTag("service_alerts"),
                    ) {
                        Row(
                            Modifier.padding(horizontal = 13.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                if (first.mode == "flight") Icons.Default.Flight else Icons.Default.Train,
                                contentDescription = null,
                                modifier = Modifier.size(20.dp),
                                tint = Color(0xFF9B1C1C),
                            )
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text("Trip update", style = MaterialTheme.typography.labelLarge)
                                Text(
                                    disruptions.take(2).joinToString(" · ") {
                                        "${it.trip_id} ${if (it.service_status == "cancelled") "cancelled" else "delayed ${it.delay_min} min"}"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Text("Review", color = Color(0xFF9B1C1C), fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }

            if (showingCompactResults) {
                item {
                    WorldSurfaceCard(Modifier.fillMaxWidth().testTag("ticket_query_summary")) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer) {
                                Icon(
                                    if (mode == "flight") Icons.Default.Flight else Icons.Default.Train,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(8.dp).size(18.dp),
                                )
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    "${placeCode(origin)}  →  ${placeCode(destination)}",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                )
                                Text(
                                    "${runCatching { java.time.LocalDate.of(year.toInt(), month.toInt(), day.toInt()).format(DateTimeFormatter.ofPattern("EEE, MMM d")) }.getOrDefault("Date pending")} · " +
                                        "$travelerCount traveler${if (travelerCount == 1) "" else "s"} · ${cabinClass.ifBlank { "All cabins" }.replaceFirstChar { it.titlecase() }}",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.testTag("ticket_query_summary_facts"),
                                )
                            }
                            TextButton(
                                onClick = { searchExpanded = true },
                                modifier = Modifier.testTag("btn_edit_search"),
                            ) { Text("Edit") }
                        }
                    }
                }
            } else {
                item {
                    WorldSurfaceCard(Modifier.fillMaxWidth()) {
                    Column(
                        Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(
                                selected = mode == "flight",
                                onClick = { mode = "flight" },
                                label = { Text("Flights") },
                                leadingIcon = { Icon(Icons.Default.Flight, contentDescription = null, Modifier.size(18.dp)) },
                                modifier = Modifier.testTag("mode_flight"),
                            )
                            FilterChip(
                                selected = mode == "train",
                                onClick = { mode = "train" },
                                label = { Text("Trains") },
                                leadingIcon = { Icon(Icons.Default.Train, contentDescription = null, Modifier.size(18.dp)) },
                                modifier = Modifier.testTag("mode_train"),
                            )
                        }
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(7.dp),
                        ) {
                            PlaceField(
                                label = "From",
                                value = origin,
                                onClick = { placePickerTarget = "origin" },
                                modifier = Modifier.weight(1f).testTag("input_origin"),
                            )
                            IconButton(
                                onClick = {
                                    val previousOrigin = origin
                                    origin = destination
                                    destination = previousOrigin
                                },
                                modifier = Modifier.testTag("btn_swap_route"),
                            ) {
                                Icon(Icons.Default.SwapHoriz, contentDescription = "Swap origin and destination")
                            }
                            PlaceField(
                                label = "To",
                                value = destination,
                                onClick = { placePickerTarget = "destination" },
                                modifier = Modifier.weight(1f).testTag("input_destination"),
                            )
                        }
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.52f),
                            modifier = Modifier.fillMaxWidth().testTag("btn_departure_date"),
                            onClick = { showDatePicker = true },
                        ) {
                            Row(Modifier.padding(horizontal = 14.dp, vertical = 13.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.CalendarMonth, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                Spacer(Modifier.width(10.dp))
                                Column(Modifier.weight(1f)) {
                                    Text("Departure", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Text(
                                        runCatching {
                                            java.time.LocalDate.of(year.toInt(), month.toInt(), day.toInt())
                                                .format(DateTimeFormatter.ofPattern("EEE, MMM d"))
                                        }.getOrDefault("Choose a date"),
                                        style = MaterialTheme.typography.titleMedium,
                                    )
                                }
                            }
                        }
                        Row(
                            Modifier.fillMaxWidth().testTag("control_traveler_count"),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("Travelers", style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
                            TextButton(
                                onClick = { travelerCount = (travelerCount - 1).coerceAtLeast(1) },
                                enabled = travelerCount > 1,
                                modifier = Modifier.testTag("btn_travelers_remove"),
                            ) { Text("−", fontSize = 20.sp) }
                            Text(travelerCount.toString(), style = MaterialTheme.typography.titleMedium, modifier = Modifier.testTag("text_traveler_count"))
                            TextButton(
                                onClick = { travelerCount = (travelerCount + 1).coerceAtMost(6) },
                                enabled = travelerCount < 6,
                                modifier = Modifier.testTag("btn_travelers_add"),
                            ) { Text("+", fontSize = 20.sp) }
                        }
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("Cabin", style = MaterialTheme.typography.labelLarge)
                            listOf("" to "Any", "economy" to "Economy", "business" to "Business").forEach { (value, label) ->
                                FilterChip(
                                    selected = cabinClass == value,
                                    onClick = { cabinClass = value },
                                    label = { Text(label, fontSize = 11.sp, maxLines = 1) },
                                    modifier = Modifier.weight(1f).testTag("chip_cabin_${value.ifBlank { "any" }}"),
                                )
                            }
                        }
                        Button(
                            enabled = origin.isNotBlank() && destination.isNotBlank() && validDate,
                            onClick = {
                                onSearch(
                                    mode,
                                    origin,
                                    destination,
                                    year.toIntOrNull(),
                                    month.toIntOrNull(),
                                    day.toIntOrNull(),
                                    travelerCount,
                                    cabinClass,
                                )
                                searchExpanded = false
                            },
                            modifier = Modifier.fillMaxWidth().height(50.dp).testTag("btn_search"),
                        ) {
                            Icon(Icons.Default.Search, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text("Search journeys")
                        }
                    }
                }
            }
            }

            item {
                Row(
                    Modifier.fillMaxWidth().padding(top = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column {
                        Text(
                            if (hasSubmittedQuery) "Search results" else "Recommended for you",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            "${visibleTrips.size} ${if (visibleTrips.size == 1) "option" else "options"} · " +
                                "$travelerCount traveler${if (travelerCount == 1) "" else "s"} · " +
                                "${cabinClass.ifBlank { "all cabins" }.replaceFirstChar { it.titlecase() }} · " +
                                (fareCeiling?.let { "≤ $${"%.0f".format(it)}" } ?: "Any fare"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.testTag("text_result_filter_summary"),
                        )
                    }
                    if (visibleTrips.isNotEmpty()) {
                        WorldStatusPill("Live inventory", WorldStatusTone.SUCCESS)
                    }
                }
            }

            if (baseTrips.isNotEmpty()) {
                item {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .testTag("ticket_result_controls"),
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        FilterChip(
                            selected = sortMode == "recommended",
                            onClick = { sortMode = "recommended" },
                            label = { Text("Best", fontSize = 11.sp, maxLines = 1) },
                            modifier = Modifier.testTag("chip_sort_recommended"),
                        )
                        FilterChip(
                            selected = directOnly,
                            onClick = { directOnly = !directOnly },
                            label = { Text("Direct", fontSize = 11.sp, maxLines = 1) },
                            modifier = Modifier.testTag("chip_filter_direct"),
                        )
                        listOf(null to "Any fare", 150.0 to "≤ $150", 200.0 to "≤ $200").forEach { (ceiling, label) ->
                            FilterChip(
                                selected = fareCeiling == ceiling,
                                onClick = { fareCeiling = ceiling },
                                label = { Text(label, fontSize = 11.sp, maxLines = 1) },
                                modifier = Modifier.testTag("chip_fare_${ceiling?.toInt() ?: "any"}"),
                            )
                        }
                        listOf("price" to "Lowest", "duration" to "Shortest", "departure" to "Earliest").forEach { (value, label) ->
                            FilterChip(
                                selected = sortMode == value,
                                onClick = { sortMode = value },
                                label = { Text(label, fontSize = 11.sp, maxLines = 1) },
                                modifier = Modifier.testTag("chip_sort_$value"),
                            )
                        }
                    }
                }
            }

            if (visibleTrips.isEmpty()) {
                item {
                    WorldSurfaceCard(Modifier.fillMaxWidth()) {
                        Column(
                            Modifier.padding(28.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Icon(
                                if (mode == "flight") Icons.Default.Flight else Icons.Default.Train,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(32.dp),
                            )
                            Spacer(Modifier.height(10.dp))
                            Text("No matching journeys", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "Try another route or travel date.",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            } else {
                items(visibleTrips, key = { it.trip_id }) { trip ->
                    TripCard(trip, now, onBook)
                }
            }
        }
    }

    if (showDatePicker) {
        val initialDate = runCatching {
            java.time.LocalDate.of(year.toInt(), month.toInt(), day.toInt())
                .atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        }.getOrDefault(tomorrow.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
        val datePickerState = rememberDatePickerState(initialSelectedDateMillis = initialDate)
        DatePickerDialog(
            onDismissRequest = { showDatePicker = false },
            confirmButton = {
                TextButton(
                    onClick = {
                        datePickerState.selectedDateMillis?.let { selected ->
                            val date = Instant.ofEpochMilli(selected).atZone(ZoneOffset.UTC).toLocalDate()
                            year = date.year.toString()
                            month = date.monthValue.toString()
                            day = date.dayOfMonth.toString()
                        }
                        showDatePicker = false
                    },
                    modifier = Modifier.testTag("btn_confirm_departure_date"),
                ) { Text("Done") }
            },
            dismissButton = {
                TextButton(onClick = { showDatePicker = false }) { Text("Cancel") }
            },
        ) {
            DatePicker(state = datePickerState)
        }
    }

    placePickerTarget?.let { target ->
        PlacePickerDialog(
            target = target,
            currentValue = if (target == "origin") origin else destination,
            options = placeOptions,
            onDismiss = { placePickerTarget = null },
            onSelect = { selected ->
                if (target == "origin") origin = selected else destination = selected
                placePickerTarget = null
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PlaceField(label: String, value: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        modifier = modifier.height(68.dp),
    ) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.LocationOn, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(7.dp))
            Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(value.ifBlank { "Choose city or airport" }, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
private fun PlacePickerDialog(
    target: String,
    currentValue: String,
    options: List<String>,
    onDismiss: () -> Unit,
    onSelect: (String) -> Unit,
) {
    var query by remember(target) { mutableStateOf("") }
    val recent = options.filter { it == currentValue || it in listOf("Shanghai", "Beijing") }
    val matches = options.filter { matchesPlaceSearch(it, query) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (target == "origin") "Choose departure" else "Choose destination") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    placeholder = { Text("Search city or airport") },
                    modifier = Modifier.fillMaxWidth().testTag("input_place_search"),
                )
                if (query.isBlank()) {
                    Text("Recent and nearby", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        recent.take(3).forEach { place ->
                            FilterChip(
                                selected = place == currentValue,
                                onClick = { onSelect(place) },
                                label = { Text(place) },
                                modifier = Modifier.testTag("recent_place_${placeCode(place).lowercase()}"),
                            )
                        }
                    }
                }
                if (matches.isEmpty()) {
                    Text("No cities or airports found", color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("place_picker_empty"))
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth().height(190.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        items(matches, key = { it }) { place ->
                            Surface(
                                onClick = { onSelect(place) },
                                shape = RoundedCornerShape(12.dp),
                                color = if (place == currentValue) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                                modifier = Modifier.fillMaxWidth().testTag("place_option_${placeCode(place).lowercase()}"),
                            ) {
                                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Icons.Default.LocationOn, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                    Spacer(Modifier.width(9.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text(place, style = MaterialTheme.typography.bodyLarge)
                                        Text(placeCode(place), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
        modifier = Modifier.semantics { testTagsAsResourceId = true }.testTag("place_picker_dialog"),
    )
}

@Composable
private fun TripCard(trip: Trip, now: Long, onBook: (Trip) -> Unit) {
    val effectiveDepart = TicketWorldPolicy.effectiveDepartAt(trip.depart_ts, trip.delay_min)
    val fareCatalog = remember(trip) { FlightFarePolicy.catalog(trip) }
    val lowestFare = remember(trip, fareCatalog) {
        runCatching {
            val extra = if (trip.mode == "flight") fareCatalog?.fares?.minOf { it.extraMinor }
                ?: return@runCatching null else 0L
            Math.addExact(FlightFarePolicy.minor(trip.price), extra)
        }.getOrNull()
    }
    val fareLabel = if (trip.mode == "flight") fareCatalog?.fares?.size?.let { "$it fare options" }
        ?: "Fares unavailable" else trip.fare_brand
    val priceLabel = lowestFare?.let { (if (trip.mode == "flight") "From " else "") + fareMoney(it) }
        ?: "Unavailable"
    val canBook = TicketWorldPolicy.canBook(trip.service_status, trip.depart_ts, trip.delay_min, trip.seats_left, 1, now) && lowestFare != null
    val statusColor = when (trip.service_status) {
        "cancelled" -> Color(0xFFC62828)
        "boarding" -> Color(0xFF1565C0)
        "departed", "arrived" -> Color(0xFF546E7A)
        else -> if (trip.delay_min > 0) Color(0xFFEF6C00) else Color(0xFF2E7D32)
    }
    WorldSurfaceCard(
        Modifier
            .fillMaxWidth()
            .testTag("trip_${trip.trip_id}")
            .semantics {
                contentDescription = "${trip.carrier} ${trip.trip_id}, ${trip.cabin_class.replace('_', ' ')}, " +
                    "${trip.origin} to ${trip.destination}, $fareLabel, $priceLabel per traveler, " +
                    "${trip.seats_left} seats left, ${if (trip.stops == 0) "direct" else "${trip.stops} stop"}"
            },
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 11.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                ) {
                    Icon(
                        if (trip.mode == "flight") Icons.Default.Flight else Icons.Default.Train,
                        contentDescription = null,
                        modifier = Modifier.padding(7.dp).size(18.dp),
                    )
                }
                Spacer(Modifier.width(9.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        trip.carrier,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        "${trip.trip_id} · $fareLabel · ${trip.cabin_class.replace('_', ' ').replaceFirstChar { it.titlecase() }}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                WorldStatusPill(
                    statusLabel(trip),
                    when {
                        trip.service_status == "cancelled" -> WorldStatusTone.CRITICAL
                        trip.delay_min > 0 -> WorldStatusTone.WARNING
                        else -> WorldStatusTone.SUCCESS
                    },
                    Modifier.testTag("trip_status_${trip.trip_id}"),
                )
            }

            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CompactJourneyEndpoint(
                    time = formatClockForDisplay(effectiveDepart),
                    code = placeCode(trip.origin),
                    city = trip.origin,
                    alignment = Alignment.Start,
                )
                Column(
                    Modifier.weight(1f).padding(horizontal = 12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        formatDuration(trip.duration_min),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Divider(Modifier.padding(vertical = 3.dp))
                    Text(
                        if (trip.stops == 0) "Direct" else "${trip.stops} stop",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                CompactJourneyEndpoint(
                    time = formatClockForDisplay(TicketWorldPolicy.effectiveArriveAt(trip.arrive_ts, trip.delay_min)),
                    code = placeCode(trip.destination),
                    city = trip.destination,
                    alignment = Alignment.End,
                )
            }

            if (trip.status_reason.isNotBlank()) {
                Text(
                    trip.status_reason.replaceFirstChar { it.titlecase() },
                    style = MaterialTheme.typography.bodySmall,
                    color = statusColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "${trip.seats_left} left${trip.terminal.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f).testTag("trip_seats_${trip.trip_id}"),
                )
                Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(0.dp)) {
                    Text(
                        priceLabel,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text("per traveler", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Spacer(Modifier.width(10.dp))
                Button(
                    enabled = canBook,
                    onClick = { onBook(trip) },
                    modifier = Modifier.height(40.dp).testTag("nav_booking_form_${trip.trip_id}"),
                ) { Text(if (canBook) "Select" else "Unavailable", fontSize = 12.sp) }
            }
        }
    }
}

@Composable
private fun CompactJourneyEndpoint(time: String, code: String, city: String, alignment: Alignment.Horizontal) {
    Column(horizontalAlignment = alignment) {
        Text(time, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(code, style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.primary)
            Text(
                city,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun JourneyEndpoint(time: String, code: String, city: String, alignment: Alignment.Horizontal) {
    Column(horizontalAlignment = alignment) {
        Text(time, style = MaterialTheme.typography.titleLarge)
        Text(code, style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.primary)
        Text(
            city,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
private fun PreBookingItineraryScreen(
    trip: Trip?,
    now: Long,
    onBack: () -> Unit,
    onContinue: (Trip) -> Unit,
    watched: Boolean,
    onWatch: (Boolean) -> Unit,
    onPriceAlerts: () -> Unit = {},
) {
    val effectiveDepart = trip?.let { TicketWorldPolicy.effectiveDepartAt(it.depart_ts, it.delay_min) } ?: 0L
    val effectiveArrive = trip?.let { TicketWorldPolicy.effectiveArriveAt(it.arrive_ts, it.delay_min) } ?: 0L
    val available = trip != null && TicketWorldPolicy.canBook(trip.service_status, trip.depart_ts, trip.delay_min, trip.seats_left, 1, now)
    Scaffold(
        modifier = Modifier.testTag("ticket_screen_prebooking_itinerary"),
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text("Itinerary and fare") },
                navigationIcon = {
                    IconButton(onClick = onBack, modifier = Modifier.testTag("btn_prebooking_itinerary_back")) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back to results")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (trip == null) {
                item { WorldSurfaceCard(Modifier.fillMaxWidth()) { Column(Modifier.padding(20.dp)) {
                    Text("Journey unavailable", style = MaterialTheme.typography.titleLarge)
                    Text("Return to results and choose another service.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                } } }
            } else {
                if (trip.mode == "flight") item {
                    WorldSurfaceCard(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = onPriceAlerts) { Text("Price drop alert") }
                            OutlinedButton(onClick = { onWatch(!watched) }, modifier = Modifier.testTag("btn_detail_follow")) {
                                Text(if (watched) "Flight updates on" else "Flight status alerts")
                            }
                        }
                    }
                }
                item {
                    WorldAppHeader(
                        eyebrow = "Price checked recently",
                        title = "${placeCode(trip.origin)} → ${placeCode(trip.destination)}",
                        subtitle = "Review the complete journey and rules before entering traveler details.",
                        trailing = { WorldStatusPill(statusLabel(trip), if (available) WorldStatusTone.SUCCESS else WorldStatusTone.CRITICAL) },
                    )
                }
                item {
                    WorldSurfaceCard(Modifier.fillMaxWidth().testTag("card_segment_timeline")) {
                        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                            Text("Segment timeline", style = MaterialTheme.typography.titleLarge)
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                JourneyEndpoint(formatClockForDisplay(effectiveDepart), placeCode(trip.origin), trip.origin, Alignment.Start)
                                Column(Modifier.weight(1f).padding(horizontal = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text(formatDuration(trip.duration_min), style = MaterialTheme.typography.labelMedium)
                                    Divider(Modifier.padding(vertical = 5.dp))
                                    Text(if (trip.stops == 0) "Direct" else "${trip.stops} stop", color = MaterialTheme.colorScheme.primary)
                                }
                                JourneyEndpoint(formatClockForDisplay(effectiveArrive), placeCode(trip.destination), trip.destination, Alignment.End)
                            }
                            Divider()
                            ItineraryLine("Service", "${trip.carrier} · ${trip.trip_id}")
                            ItineraryLine("Departure", "${formatDateForDisplay(effectiveDepart)} · ${trip.terminal.ifBlank { "Terminal to be announced" }}")
                            ItineraryLine("Arrival", "${formatDateForDisplay(effectiveArrive)} · ${trip.arrival_terminal.ifBlank { "Terminal to be announced" }}")
                            ItineraryLine("Cabin", trip.cabin_class.replace('_', ' ').replaceFirstChar { it.titlecase() })
                        }
                    }
                }
                item {
                    WorldSurfaceCard(Modifier.fillMaxWidth().testTag("card_fare_rules")) {
                        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Column { Text(trip.fare_brand, style = MaterialTheme.typography.titleLarge); Text("Fare conditions", color = MaterialTheme.colorScheme.onSurfaceVariant) }
                                Text("$${"%.2f".format(trip.price)}", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.primary)
                            }
                            Divider()
                            FarePolicyLine("Baggage", trip.baggage_policy, "tag_baggage_policy")
                            FarePolicyLine("Changes", trip.change_policy, "tag_change_policy")
                            FarePolicyLine("Refunds", trip.refund_policy, "tag_refund_policy")
                            Text("${trip.seats_left} seats currently available · quote updates if inventory or fare changes", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                item {
                    Button(
                        enabled = available,
                        onClick = { onContinue(trip) },
                        modifier = Modifier.fillMaxWidth().height(54.dp).testTag("btn_continue_traveler_review"),
                    ) { Text(if (available) "Continue with ${trip.fare_brand}" else "Journey unavailable") }
                }
            }
        }
    }
}

@Composable
private fun FarePolicyLine(label: String, detail: String, tag: String) {
    Column(Modifier.fillMaxWidth().testTag(tag)) {
        Text(label, style = MaterialTheme.typography.labelLarge)
        Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
private fun BookingScreen(
    trip: Trip?,
    now: Long,
    fareId: String,
    busy: Boolean,
    profiles: List<TravelerProfile>,
    requestedTravelerCount: Int,
    onBack: () -> Unit,
    onBook: (Trip, TicketBookingSubmission) -> Unit,
) {
    val travelerCount = requestedTravelerCount.coerceIn(1, 6)
    var travelerDrafts by remember(profiles, travelerCount) {
        mutableStateOf(
            List(travelerCount) { index ->
                profiles.getOrNull(index)?.let { profile ->
                    TicketTravelerDraft(
                        profileId = profile.traveler_id,
                        name = profile.name,
                        documentType = profile.document_type.ifBlank { "passport" },
                        documentNumber = profile.document_number,
                        seatPreference = profile.seat_preference.ifBlank { "no_preference" },
                        baggageSelection = "included",
                        loyaltyLabel = profile.loyalty_label,
                    )
                } ?: TicketTravelerDraft()
            }
        )
    }
    var insuranceId by remember(trip?.trip_id, fareId) { mutableStateOf("none") }
    val requestId = remember(trip?.trip_id, fareId) { "gui_${java.util.UUID.randomUUID()}" }
    val catalog = trip?.let(FlightFarePolicy::catalog)
    val quote = remember(trip, fareId, travelerDrafts, insuranceId) {
        trip?.takeIf { it.mode == "flight" }?.let { runCatching { FlightFarePolicy.quote(it, fareId, travelerDrafts.map { t -> t.baggageSelection }, insuranceId) }.getOrNull() }
    }
    var contactEmail by remember(profiles) { mutableStateOf(profiles.firstOrNull()?.contact_email.orEmpty()) }
    var policyAcknowledged by remember { mutableStateOf(false) }
    LaunchedEffect(quote?.token) { policyAcknowledged = false }
    fun updateTraveler(index: Int, transform: (TicketTravelerDraft) -> TicketTravelerDraft) {
        travelerDrafts = travelerDrafts.toMutableList().also { it[index] = transform(it[index]) }
    }
    val travelersValid = travelerDrafts.all {
        it.name.isNotBlank() && it.documentType in setOf("passport", "national_id") &&
            TravelDocumentPolicy.valid(it.documentType, it.documentNumber)
    }
    val contactValid = contactEmail.matches(Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$"))
    val incompleteTravelers = travelerDrafts.mapIndexedNotNull { index, draft ->
        if (draft.name.isBlank() || !TravelDocumentPolicy.valid(draft.documentType, draft.documentNumber)) index + 1 else null
    }
    val validQuote = trip?.mode != "flight" || quote != null
    val serviceAvailable = trip != null && TicketWorldPolicy.canBook(
        trip.service_status, trip.depart_ts, trip.delay_min, trip.seats_left, travelerDrafts.size, now,
    )
    val validationSummary = when {
        trip == null || trip.service_status !in setOf("scheduled", "boarding") ||
            TicketWorldPolicy.effectiveDepartAt(trip.depart_ts, trip.delay_min) <= now ->
            "This service is no longer available. Go back and choose another journey."
        !validQuote -> "This fare is unavailable. Go back and choose another fare."
        incompleteTravelers.isNotEmpty() -> "Complete name and full document number for traveler${if (incompleteTravelers.size > 1) "s" else ""} ${incompleteTravelers.joinToString()}."
        !contactValid -> "Enter a valid booking contact email."
        !policyAcknowledged -> "Review and accept the fare rules."
        trip != null && trip.seats_left < travelerDrafts.size -> "Only ${trip.seats_left} seats remain for ${travelerDrafts.size} travelers."
        else -> "All traveler details are ready for secure payment."
    }
    Scaffold(
        modifier = Modifier.testTag("ticket_screen_book"),
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            if (trip != null) Surface(shadowElevation = 8.dp) {
                Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(validationSummary, style = MaterialTheme.typography.bodySmall,
                        color = if (serviceAvailable && validQuote && travelersValid && contactValid && policyAcknowledged) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
                    Button(
                        enabled = !busy && serviceAvailable && validQuote && travelersValid && contactValid && policyAcknowledged,
                        onClick = {
                            onBook(
                                trip,
                                TicketBookingSubmission(
                                    travelers = travelerDrafts.map { draft ->
                                        TicketTravelerSpec(
                                            profileId = draft.profileId,
                                            name = draft.name.trim(),
                                            documentType = draft.documentType,
                                            documentNumber = TravelDocumentPolicy.normalize(draft.documentNumber),
                                            seatPreference = draft.seatPreference,
                                            baggageSelection = draft.baggageSelection,
                                            loyaltyLabel = draft.loyaltyLabel,
                                        )
                                    },
                                    contactEmail = contactEmail.trim(),
                                    policyAcknowledged = policyAcknowledged,
                                    quoteResourceVersion = trip.resource_version,
                                    fareId = if (trip.mode == "flight") fareId else "",
                                    insuranceId = insuranceId,
                                    quoteToken = quote?.token.orEmpty(),
                                    requestId = requestId + "_" + quote?.token.orEmpty().take(8),
                                )
                            )
                        },
                        modifier = Modifier.fillMaxWidth().height(54.dp).testTag("btn_confirm_book"),
                    ) { Text(if (busy) "Creating booking…" else "Continue to Pay · ${fareMoney(quote?.totalMinor ?: FlightFarePolicy.minor(trip.price * travelerDrafts.size))}") }
                }
            }
        },
        topBar = {
            TopAppBar(
                title = { Text("Review booking") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back to results")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                ),
            )
        },
    ) { scaffoldPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(scaffoldPadding),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (trip == null) {
                item {
                    WorldSurfaceCard(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(22.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                            Text("Journey unavailable", style = MaterialTheme.typography.titleLarge)
                            Text(
                                "This service changed or is no longer bookable. Return to search for another option.",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Button(onClick = onBack) { Text("Return to results") }
                        }
                    }
                }
            } else {
                item {
                    WorldAppHeader(
                        eyebrow = "Step 1 of 2",
                        title = "Confirm your trip",
                        subtitle = "The fare and inventory are checked again before a payment request is created.",
                        trailing = {
                            WorldStatusPill(
                                statusLabel(trip),
                                if (trip.delay_min > 0) WorldStatusTone.WARNING else WorldStatusTone.SUCCESS,
                            )
                        },
                    )
                }
                item {
                    WorldSurfaceCard(Modifier.fillMaxWidth().testTag("book_summary")) {
                        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(13.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Surface(
                                    shape = CircleShape,
                                    color = MaterialTheme.colorScheme.primaryContainer,
                                ) {
                                    Icon(
                                        if (trip.mode == "flight") Icons.Default.Flight else Icons.Default.Train,
                                        contentDescription = null,
                                        modifier = Modifier.padding(10.dp),
                                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                    )
                                }
                                Spacer(Modifier.width(10.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(trip.carrier, style = MaterialTheme.typography.titleMedium)
                                    Text(
                                        "${trip.trip_id} · ${trip.cabin_class.replace('_', ' ')}",
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Text(
                                    "$${"%.2f".format(trip.price)}",
                                    style = MaterialTheme.typography.titleLarge,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                JourneyEndpoint(
                                    formatClockForDisplay(TicketWorldPolicy.effectiveDepartAt(trip.depart_ts, trip.delay_min)),
                                    placeCode(trip.origin),
                                    trip.origin,
                                    Alignment.Start,
                                )
                                Column(
                                    Modifier.weight(1f).padding(horizontal = 12.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                ) {
                                    Text(formatDuration(trip.duration_min), style = MaterialTheme.typography.labelMedium)
                                    Divider(Modifier.padding(vertical = 5.dp))
                                    Text(if (trip.stops == 0) "Direct" else "${trip.stops} stop", color = MaterialTheme.colorScheme.primary)
                                }
                                JourneyEndpoint(
                                    formatClockForDisplay(TicketWorldPolicy.effectiveArriveAt(trip.arrive_ts, trip.delay_min)),
                                    placeCode(trip.destination),
                                    trip.destination,
                                    Alignment.End,
                                )
                            }
                            Text(
                                formatDateForDisplay(trip.depart_ts),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                items(travelerDrafts.indices.toList(), key = { it }) { index ->
                    val draft = travelerDrafts[index]
                    WorldSurfaceCard(Modifier.fillMaxWidth().testTag("card_booking_traveler_${index + 1}")) {
                        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("Traveler ${index + 1}", style = MaterialTheme.typography.titleLarge)
                                if (draft.profileId.isNotBlank()) WorldStatusPill("Saved", WorldStatusTone.SUCCESS)
                            }
                            OutlinedTextField(
                                draft.name,
                                { value -> updateTraveler(index) { it.copy(name = value) } },
                                label = { Text("Full name") },
                                placeholder = { Text("As shown on travel document") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth().testTag(if (index == 0) "passenger_field" else "passenger_field_${index + 1}"),
                            )
                            Text("Travel document", style = MaterialTheme.typography.titleMedium)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                listOf("passport" to "Passport", "national_id" to "National ID").forEach { (value, label) ->
                                    FilterChip(
                                        selected = draft.documentType == value,
                                        onClick = { updateTraveler(index) { it.copy(documentType = value) } },
                                        label = { Text(label) },
                                        modifier = Modifier.testTag(if (index == 0) "document_type_$value" else "document_type_${index + 1}_$value"),
                                    )
                                }
                            }
                            OutlinedTextField(
                                value = draft.documentNumber,
                                onValueChange = { value -> updateTraveler(index) { it.copy(documentNumber = TravelDocumentPolicy.normalize(value)) } },
                                label = { Text("Full document number") },
                                supportingText = { Text("Enter the full passport or national ID number") },
                                isError = draft.documentNumber.isNotEmpty() && !TravelDocumentPolicy.valid(draft.documentType, draft.documentNumber),
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth().testTag(if (index == 0) "input_document_number" else "input_document_number_${index + 1}"),
                            )
                            Text("Baggage", style = MaterialTheme.typography.titleMedium)
                            if (quote != null && catalog != null) {
                                Text(FlightFarePolicy.baggageRules(quote.fare), style = MaterialTheme.typography.bodySmall)
                                listOf("included", "checked_20", "checked_30").filter { it == "included" || (if (it == "checked_20") 20 else 30) > quote.fare.checkedKg }.forEach { value ->
                                    val bag = FlightFarePolicy.baggage(catalog, quote.fare, value)
                                    val label = if (value == "included") "Included allowance · $0.00" else "${FlightFarePolicy.baggageLabel(bag.checkedKg)} · +${fareMoney(bag.extraMinor)}"
                                    FilterChip(selected = draft.baggageSelection == value || (value == "included" && draft.baggageSelection in setOf("cabin_bag", "personal_item")),
                                        onClick = { updateTraveler(index) { it.copy(baggageSelection = value) } }, label = { Text(label) },
                                        modifier = Modifier.fillMaxWidth().testTag(if (index == 0) "baggage_$value" else "baggage_${index + 1}_$value"))
                                }
                            } else { Text(trip.baggage_policy) }
                            Text("Seat preference", style = MaterialTheme.typography.titleMedium)
                            listOf(
                                listOf("no_preference" to "Any seat", "window" to "Window"),
                                listOf("aisle" to "Aisle", "quiet" to "Quiet area"),
                            ).forEach { row ->
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    row.forEach { (value, label) ->
                                        FilterChip(
                                            selected = draft.seatPreference == value,
                                            onClick = { updateTraveler(index) { it.copy(seatPreference = value) } },
                                            label = { Text(label) },
                                            modifier = Modifier.weight(1f).testTag(if (index == 0) "draft_seat_$value" else "draft_seat_${index + 1}_$value"),
                                        )
                                    }
                                }
                            }
                            Text(
                                "The carrier confirms the final seat assignment.",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                if (quote != null && catalog != null) item {
                    FlightInsuranceOptions(catalog, insuranceId, travelerDrafts.size) { insuranceId = it }
                }
                item {
                    WorldSurfaceCard(Modifier.fillMaxWidth().testTag("card_booking_contact")) {
                        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Booking contact", style = MaterialTheme.typography.titleLarge)
                            OutlinedTextField(
                                value = contactEmail,
                                onValueChange = { contactEmail = it.take(120) },
                                label = { Text("Contact email") },
                                supportingText = { Text("One contact receives carrier changes and receipts for all travelers") },
                                isError = contactEmail.isNotEmpty() && !contactValid,
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth().testTag("input_traveler_email"),
                            )
                        }
                    }
                }
                item {
                    WorldSurfaceCard(Modifier.fillMaxWidth().testTag("card_fare_acknowledgement")) {
                        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.Top) {
                            Checkbox(
                                checked = policyAcknowledged,
                                onCheckedChange = { policyAcknowledged = it },
                                modifier = Modifier.testTag("check_fare_policy"),
                            )
                            Spacer(Modifier.width(8.dp))
                            Column {
                                Text("I reviewed the fare rules", style = MaterialTheme.typography.titleMedium)
                                Text(quote?.fare?.let { FlightFarePolicy.changeRules(it) + ". " + FlightFarePolicy.refundRules(it) } ?: "${trip.change_policy}. ${trip.refund_policy}.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text("Fare checked against current inventory", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }
                item {
                    WorldSurfaceCard(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Fare summary", style = MaterialTheme.typography.titleLarge)
                            Text(quote?.fare?.title ?: trip.fare_brand, style = MaterialTheme.typography.titleMedium)
                            FareLine("Adult fare", "${fareMoney(quote?.unitFareMinor ?: FlightFarePolicy.minor(trip.price))} × ${travelerDrafts.size}")
                            quote?.let {
                                FareLine("Extra checked baggage", fareMoney(it.baggageTotalMinor))
                                FareLine(it.insurance?.title ?: "Insurance · not selected", fareMoney(it.insuranceTotalMinor))
                            }
                            FareLine("Taxes and carrier fees", "Included")
                            Divider()
                            FareLine("Total", fareMoney(quote?.totalMinor ?: FlightFarePolicy.minor(trip.price * travelerDrafts.size)), emphasized = true)
                        }
                    }
                }
                item {
                    WorldSurfaceCard(Modifier.fillMaxWidth()) {
                        Row(Modifier.padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
                            Surface(shape = CircleShape, color = Color(0xFFD7F4E3)) {
                                Text("✓", modifier = Modifier.padding(10.dp), color = Color(0xFF075C3D), fontWeight = FontWeight.Bold)
                            }
                            Spacer(Modifier.width(12.dp))
                            Column {
                                Text("Secure payment handoff", style = MaterialTheme.typography.titleMedium)
                                Text(
                                    "Review the amount and confirm payment in Pay to complete your booking.",
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
                item {
                    Text(
                        validationSummary,
                        color = if (serviceAvailable && validQuote && travelersValid && contactValid && policyAcknowledged) Color(0xFF075C3D) else MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.fillMaxWidth().testTag("booking_validation_summary"),
                    )
                }

            }
        }
    }
}

@Composable
private fun OrderScreen(
    orders: List<TicketOrder>,
    trips: Map<String, Trip>,
    now: Long,
    onBack: () -> Unit,
    onCancel: (TicketOrder) -> Unit,
    onOpenPayment: (TicketOrder) -> Unit,
    onOpenOrder: (TicketOrder) -> Unit,
    onProfile: () -> Unit,
) {
    var cancelCandidate by remember { mutableStateOf<TicketOrder?>(null) }
    Scaffold(
        modifier = Modifier.testTag("ticket_screen_orders"),
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            JourneyBottomBar(selected = "trips", onExplore = onBack, onOrders = {}, onProfile = onProfile)
        },
    ) { scaffoldPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(scaffoldPadding).testTag("orders_list"),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(
                start = 18.dp,
                end = 18.dp,
                top = 16.dp,
                bottom = 24.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("My trips", style = MaterialTheme.typography.headlineLarge)
                        Text(
                            "${orders.count { it.status in setOf("pending_payment", "paid", "rebooking_pending", "rebooking_attention") && it.journey_status != "completed" }} active · ${orders.size} total",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.primaryContainer,
                    ) {
                        Icon(
                            Icons.Default.ConfirmationNumber,
                            contentDescription = null,
                            modifier = Modifier.padding(12.dp),
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                    }
                }
            }

            if (orders.isEmpty()) {
                item {
                    WorldSurfaceCard(Modifier.fillMaxWidth()) {
                        Column(
                            Modifier.padding(30.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Icon(
                                Icons.Default.ConfirmationNumber,
                                contentDescription = null,
                                modifier = Modifier.size(36.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.height(12.dp))
                            Text("No journeys yet", style = MaterialTheme.typography.titleLarge)
                            Text(
                                "Bookings and live service updates will appear here.",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.height(16.dp))
                            Button(onClick = onBack) { Text("Explore journeys") }
                        }
                    }
                }
            } else {
                items(orders, key = { it.order_id }) { order ->
                    val trip = trips[order.trip_id]
                    val effectiveDepartAt = trip?.let {
                        TicketWorldPolicy.effectiveDepartAt(it.depart_ts, it.delay_min)
                    } ?: order.depart_ts
                    val effectiveArriveAt = trip?.let {
                        TicketWorldPolicy.effectiveArriveAt(it.arrive_ts, it.delay_min)
                    } ?: effectiveDepartAt
                    val disrupted = order.journey_status == "disrupted" || trip?.service_status == "cancelled"
                    val orderTone = when {
                        disrupted -> WorldStatusTone.CRITICAL
                        order.status == "pending_payment" -> WorldStatusTone.WARNING
                        order.status == "paid" -> WorldStatusTone.SUCCESS
                        else -> WorldStatusTone.NEUTRAL
                    }
                    WorldSurfaceCard(
                        modifier = Modifier.fillMaxWidth().testTag("order_${order.order_id}"),
                        onClick = { onOpenOrder(order) },
                    ) {
                        Column(Modifier.padding(17.dp), verticalArrangement = Arrangement.spacedBy(11.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Surface(
                                    shape = CircleShape,
                                    color = if (disrupted) Color(0xFFFFDAD6) else MaterialTheme.colorScheme.primaryContainer,
                                ) {
                                    Icon(
                                        if (order.mode == "flight") Icons.Default.Flight else Icons.Default.Train,
                                        contentDescription = null,
                                        modifier = Modifier.padding(10.dp),
                                        tint = if (disrupted) Color(0xFF8C1D18) else MaterialTheme.colorScheme.onPrimaryContainer,
                                    )
                                }
                                Spacer(Modifier.width(10.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(order.carrier, style = MaterialTheme.typography.titleMedium)
                                    Text(
                                        "${order.trip_id} · ${order.passenger}",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                WorldStatusPill(
                                    when {
                                        order.status == "rebooking_attention" -> "Needs review"
                                        order.status in setOf("cancelled", "refund_pending", "refunded") -> order.status.replace('_', ' ').replaceFirstChar { it.titlecase() }
                                        disrupted -> "Disrupted"
                                        order.status == "pending_payment" -> "Payment due"
                                        order.status == "paid" -> "Confirmed"
                                        else -> order.status.replace('_', ' ')
                                    },
                                    orderTone,
                                    Modifier.testTag("order_status_${order.order_id}"),
                                )
                            }

                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                JourneyEndpoint(formatClockForDisplay(effectiveDepartAt), placeCode(order.origin), order.origin, Alignment.Start)
                                Column(
                                    Modifier.weight(1f).padding(horizontal = 12.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                ) {
                                    Icon(Icons.Default.Flight, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                                    Divider(Modifier.padding(vertical = 5.dp))
                                    Text(formatDateForDisplay(effectiveDepartAt), style = MaterialTheme.typography.labelMedium)
                                }
                                JourneyEndpoint(formatClockForDisplay(effectiveArriveAt), placeCode(order.destination), order.destination, Alignment.End)
                            }

                            Text(
                                "Departs ${formatTimeForDisplay(effectiveDepartAt)}",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.testTag("order_departure_${order.order_id}"),
                            )
                            Text(
                                "Arrives ${formatTimeForDisplay(effectiveArriveAt)}",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.testTag("order_arrival_${order.order_id}"),
                            )
                            trip?.takeIf { it.delay_min > 0 }?.let {
                                Text(
                                    "Originally ${formatTimeForDisplay(it.depart_ts)}",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.testTag("order_scheduled_departure_${order.order_id}"),
                                )
                            }

                            if (disrupted) {
                                Surface(
                                    shape = RoundedCornerShape(14.dp),
                                    color = Color(0xFFFFE9E6),
                                ) {
                                    Column(Modifier.padding(13.dp)) {
                                        Text(
                                            trip?.let(::statusLabel) ?: "Service disrupted",
                                            color = Color(0xFF8C1D18),
                                            style = MaterialTheme.typography.titleMedium,
                                        )
                                        Text(
                                            trip?.status_reason?.takeIf { it.isNotBlank() }
                                                ?.replaceFirstChar { it.titlecase() }
                                                ?: "Choose another service when you are ready.",
                                            color = Color(0xFF6E2B27),
                                        )
                                    }
                                }
                            }

                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        "${order.cabin_class.replace('_', ' ').replaceFirstChar { it.titlecase() }} · ${order.seat_preference.replace('_', ' ')}",
                                        style = MaterialTheme.typography.bodyMedium,
                                        modifier = Modifier.testTag("order_seat_${order.order_id}"),
                                    )
                                    Text(
                                        "${journeyStatusLabel(order.journey_status)} · updated ${RelativeTime.label(order.updated_at, now)}",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = if (disrupted) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.testTag("order_journey_status_${order.order_id}"),
                                    )
                                }
                                Text(
                                    "$${"%.2f".format(order.price)}",
                                    style = MaterialTheme.typography.titleLarge,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }

                            if (order.status == "rebooking_attention") {
                                Text("The replacement was cancelled after a fare refund. Your original booking is retained. Review Payments, then contact travel support.",
                                    color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("order_rebooking_attention"))
                            }
                            if (order.status in setOf("pending_payment", "rebooking_pending") ||
                                (order.status in setOf("pending_payment", "paid") && order.journey_status == "upcoming")
                            ) {
                                Divider()
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                    if (order.status in setOf("pending_payment", "paid") && order.journey_status == "upcoming") {
                                        TextButton(
                                            onClick = { cancelCandidate = order },
                                            enabled = canCancelTicket(order),
                                            modifier = Modifier.testTag("cancel_order_${order.order_id}"),
                                        ) { Text(if (canCancelTicket(order)) "Cancel" else "Non-refundable", color = MaterialTheme.colorScheme.error) }
                                    }
                                    if (order.status in setOf("pending_payment", "rebooking_pending")) {
                                        Button(
                                            onClick = { onOpenPayment(order) },
                                            modifier = Modifier.testTag("pay_order_${order.order_id}"),
                                        ) { Text(if (order.status == "rebooking_pending") "Review fare adjustment" else "Review payment") }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    cancelCandidate?.let { order ->
        AlertDialog(
            onDismissRequest = { cancelCandidate = null },
            title = { Text(if (order.status == "paid") "Cancel and request refund?" else "Cancel reservation?") },
            text = {
                Text(
                    if (order.status == "paid") {
                        "The journey will be cancelled and a full refund of $${"%.2f".format(order.price)} will be requested through Payments."
                    } else {
                        "The reserved seat will be released. No payment has been completed."
                    }
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onCancel(order)
                        cancelCandidate = null
                    },
                    modifier = Modifier.testTag("btn_confirm_cancel_ticket"),
                ) { Text(if (order.status == "paid") "Cancel and refund" else "Cancel reservation") }
            },
            dismissButton = {
                TextButton(
                    onClick = { cancelCandidate = null },
                    modifier = Modifier.testTag("btn_keep_ticket"),
                ) { Text("Keep journey") }
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ItineraryDetailScreen(
    order: TicketOrder,
    travelers: List<OrderTraveler>,
    trip: Trip?,
    now: Long,
    disruptionCase: DisruptionCase?,
    replacementTrips: List<Trip>,
    onBack: () -> Unit,
    onCancel: () -> Unit,
    onAddToCalendar: () -> Unit,
    onContactSupport: () -> Unit,
    onOpenPayment: () -> Unit,
    onAcceptRebooking: (DisruptionCase, Trip) -> Unit,
    onDeclineRebooking: (DisruptionCase) -> Unit,
) {
    var showCancelDialog by remember { mutableStateOf(false) }
    var showRebookingDialog by remember(disruptionCase?.case_id) { mutableStateOf(false) }
    val effectiveDepartAt = trip?.let { TicketWorldPolicy.effectiveDepartAt(it.depart_ts, it.delay_min) } ?: order.depart_ts
    val effectiveArriveAt = trip?.let { TicketWorldPolicy.effectiveArriveAt(it.arrive_ts, it.delay_min) } ?: effectiveDepartAt
    val disrupted = order.journey_status == "disrupted" || trip?.service_status == "cancelled"
    Scaffold(
        modifier = Modifier.testTag("ticket_screen_itinerary_${order.order_id}"),
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Trip details", fontWeight = FontWeight.Bold)
                        Text(order.trip_id, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack, modifier = Modifier.testTag("btn_itinerary_back")) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item {
                WorldSurfaceCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Surface(
                                shape = CircleShape,
                                color = if (disrupted) Color(0xFFFFDAD6) else MaterialTheme.colorScheme.primaryContainer,
                            ) {
                                Icon(
                                    if (order.mode == "flight") Icons.Default.Flight else Icons.Default.Train,
                                    contentDescription = null,
                                    modifier = Modifier.padding(12.dp),
                                    tint = if (disrupted) Color(0xFF8C1D18) else MaterialTheme.colorScheme.primary,
                                )
                            }
                            Column(Modifier.padding(start = 12.dp).weight(1f)) {
                                Text(order.carrier, style = MaterialTheme.typography.titleLarge)
                                Text(
                                    "${order.mode.replaceFirstChar { it.titlecase() }} · ${order.cabin_class.replace('_', ' ')}",
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            WorldStatusPill(
                                when {
                                    order.status == "rebooking_attention" -> "Needs review"
                                    order.status in setOf("cancelled", "refund_pending", "refunded") -> order.status.replace('_', ' ').replaceFirstChar { it.titlecase() }
                                    disrupted -> "Disrupted"
                                    order.status == "pending_payment" -> "Payment due"
                                    order.status == "paid" -> "Confirmed"
                                    else -> order.status.replace('_', ' ')
                                },
                                when {
                                    disrupted -> WorldStatusTone.CRITICAL
                                    order.status == "pending_payment" -> WorldStatusTone.WARNING
                                    order.status == "paid" -> WorldStatusTone.SUCCESS
                                    else -> WorldStatusTone.NEUTRAL
                                },
                            )
                        }
                        if (order.status == "rebooking_attention") {
                            Text("The replacement was cancelled after a fare refund. Your original booking is retained. Review Payments, then contact travel support.",
                                color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("order_rebooking_attention"))
                        }
                        Divider()
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            JourneyEndpoint(formatClockForDisplay(effectiveDepartAt), placeCode(order.origin), order.origin, Alignment.Start)
                            Column(Modifier.weight(1f).padding(horizontal = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(durationLabel(trip?.duration_min ?: 0), style = MaterialTheme.typography.labelMedium)
                                Divider(Modifier.padding(vertical = 6.dp))
                                Text(if ((trip?.stops ?: 0) == 0) "Direct" else "${trip?.stops} stop", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
                            }
                            JourneyEndpoint(formatClockForDisplay(effectiveArriveAt), placeCode(order.destination), order.destination, Alignment.End)
                        }
                        Text(formatDateForDisplay(effectiveDepartAt), style = MaterialTheme.typography.titleMedium)
                        trip?.terminal?.takeIf(String::isNotBlank)?.let { terminal ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.LocationOn, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                Text("  Gate / platform $terminal", fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }
            if (trip != null && (trip.delay_min > 0 || disrupted)) {
                item {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = if (disrupted) Color(0xFFFFE9E6) else Color(0xFFFFF1CE),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            Text(statusLabel(trip), style = MaterialTheme.typography.titleMedium, color = if (disrupted) Color(0xFF8C1D18) else Color(0xFF6E5200))
                            Text(
                                trip.status_reason.takeIf(String::isNotBlank)?.replaceFirstChar { it.titlecase() }
                                    ?: "The carrier updated this journey ${RelativeTime.label(trip.last_updated_at, now)}.",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (trip.delay_min > 0) Text("Originally ${formatTimeForDisplay(trip.depart_ts)}", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
            if (disruptionCase != null) {
                item {
                    WorldSurfaceCard(Modifier.fillMaxWidth().testTag("card_disruption_recovery")) {
                        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("Choose what happens next", style = MaterialTheme.typography.titleLarge)
                            Text(
                                "The carrier cancelled this journey. Compare available services on the same route before accepting a replacement.",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text("Reason: ${disruptionCase.reason}", style = MaterialTheme.typography.bodyMedium)
                            if (replacementTrips.isEmpty()) {
                                Text("No replacement is currently available. You can keep this case open and try again later.", color = MaterialTheme.colorScheme.error)
                            } else {
                                Button(
                                    onClick = { showRebookingDialog = true },
                                    modifier = Modifier.fillMaxWidth().testTag("btn_itinerary_rebook"),
                                ) { Text("Compare ${replacementTrips.size} replacement${if (replacementTrips.size == 1) "" else "s"}") }
                            }
                            OutlinedButton(
                                onClick = { onDeclineRebooking(disruptionCase) },
                                modifier = Modifier.fillMaxWidth().testTag("btn_itinerary_decline_rebooking"),
                            ) { Text("Decline replacement") }
                        }
                    }
                }
            }
            item {
                WorldSurfaceCard(Modifier.fillMaxWidth().testTag("card_order_travelers")) {
                    Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("Travelers and booking", style = MaterialTheme.typography.titleLarge)
                        if (travelers.isEmpty()) {
                            ItineraryLine("Traveler", order.passenger.ifBlank { "Guest" })
                            ItineraryLine("Document", if (order.document_last4.isBlank()) "Not stored" else "${order.document_type.replace('_', ' ')} · •••• ${order.document_last4}")
                            ItineraryLine("Seat request", seatPreferenceLabel(order.seat_preference))
                            ItineraryLine("Baggage", baggageSelectionLabel(order.baggage_selection))
                        } else {
                            travelers.forEach { traveler ->
                                ItineraryLine("Traveler ${traveler.position}", traveler.name)
                                ItineraryLine(
                                    "Document",
                                    "${traveler.document_type.replace('_', ' ').replaceFirstChar { it.titlecase() }} · •••• ${traveler.document_last4}",
                                )
                                ItineraryLine("Seat request", seatPreferenceLabel(traveler.seat_preference))
                                ItineraryLine("Baggage", baggageSelectionLabel(traveler.baggage_selection))
                            }
                        }
                        ItineraryLine("Contact", order.contact_email.ifBlank { "Not provided" })
                        ItineraryLine("Traveler count", order.traveler_count.toString())
                        ItineraryLine("Booking reference", ticketConfirmationNumber(order.order_handle, order.order_id))
                        ItineraryLine("Journey state", journeyStatusLabel(order.journey_status))
                        ItineraryLine("Payment status", paymentStatusLabel(order.status))
                        val savedQuote = FlightFarePolicy.saved(order.fare_quote_json)
                        ItineraryLine("Fare", "$${"%.2f".format(order.unit_price)} × ${order.traveler_count}")
                        if (savedQuote != null) {
                            ItineraryLine("Extra baggage", fareMoney(savedQuote.baggageTotalMinor))
                            savedQuote.baggage.forEachIndexed { index, bag -> ItineraryLine("Traveler ${index + 1} allowance", "${savedQuote.fare.cabinKg} kg cabin · ${FlightFarePolicy.baggageLabel(bag.checkedKg)}") }
                            ItineraryLine("Insurance", savedQuote.insurance?.title ?: "Not selected")
                            savedQuote.insurance?.let {
                                ItineraryLine("Premium", "${fareMoney(savedQuote.insuranceTotalMinor)} · ${if (order.status == "paid") "Active" else if (order.status == "pending_payment") "Awaiting payment" else "Closed"}")
                                Text(it.terms, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        ItineraryLine("Order total", "$${"%.2f".format(order.price)}")
                        Divider()
                        FarePolicyLine("Fare", order.fare_brand_snapshot, "order_fare_brand")
                        FarePolicyLine("Changes", order.change_policy_snapshot.ifBlank { "See carrier policy" }, "order_change_policy")
                        FarePolicyLine("Refunds", order.refund_policy_snapshot.ifBlank { "See carrier policy" }, "order_refund_policy")
                    }
                }
            }
            if (order.status in setOf("pending_payment", "rebooking_pending")) {
                item {
                    Button(
                        onClick = onOpenPayment,
                        modifier = Modifier.fillMaxWidth().height(54.dp).testTag("btn_itinerary_payment"),
                    ) { Text("Review payment") }
                }
            }
            item {
                WorldSurfaceCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Trip actions", style = MaterialTheme.typography.titleMedium)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = onAddToCalendar,
                                modifier = Modifier.weight(1f).testTag("btn_itinerary_add_calendar"),
                            ) {
                                Icon(Icons.Default.CalendarMonth, contentDescription = null)
                                Spacer(Modifier.width(6.dp))
                                Text("Calendar")
                            }
                            OutlinedButton(
                                onClick = onContactSupport,
                                modifier = Modifier.weight(1f).testTag("btn_itinerary_support"),
                            ) {
                                Icon(Icons.Default.Person, contentDescription = null)
                                Spacer(Modifier.width(6.dp))
                                Text("Support")
                            }
                        }
                        if (order.status !in setOf("cancelled", "refunded") && order.journey_status != "completed") {
                            OutlinedButton(
                                onClick = { showCancelDialog = true },
                                enabled = canCancelTicket(order),
                                modifier = Modifier.fillMaxWidth().testTag("btn_itinerary_cancel"),
                            ) { Text(if (!canCancelTicket(order)) "Non-refundable after payment" else if (order.status == "paid") "Cancel and request refund" else "Cancel reservation") }
                        }
                    }
                }
            }
            item {
                Text(
                    "Carrier status and departure information update as the journey progresses.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
    if (showCancelDialog) {
        AlertDialog(
            onDismissRequest = { showCancelDialog = false },
            title = { Text(if (order.status in setOf("paid", "rebooking_pending")) "Cancel and request refund?" else "Cancel reservation?") },
            text = {
                Text(
                    if (order.status in setOf("paid", "rebooking_pending")) {
                        "The journey will be cancelled and a full refund of $${"%.2f".format(order.price)} will be requested through Payments."
                    } else {
                        "The reserved seat will be released. No payment has been completed."
                    },
                )
            },
            confirmButton = {
                TextButton(
                    onClick = { showCancelDialog = false; onCancel() },
                    modifier = Modifier.testTag("btn_itinerary_confirm_cancel"),
                ) { Text(if (order.status in setOf("paid", "rebooking_pending")) "Cancel and refund" else "Cancel reservation") }
            },
            dismissButton = {
                TextButton(onClick = { showCancelDialog = false }, modifier = Modifier.testTag("btn_itinerary_keep")) {
                    Text("Keep journey")
                }
            },
        )
    }
    if (showRebookingDialog && disruptionCase != null) {
        AlertDialog(
            onDismissRequest = { showRebookingDialog = false },
            title = { Text("Available replacements") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    replacementTrips.take(4).forEach { candidate ->
                        OutlinedButton(
                            onClick = {
                                showRebookingDialog = false
                                onAcceptRebooking(disruptionCase, candidate)
                            },
                            modifier = Modifier.fillMaxWidth().testTag("btn_select_replacement_${candidate.trip_id}"),
                        ) {
                            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.Start) {
                                Text("${candidate.carrier} · ${candidate.trip_id}", fontWeight = FontWeight.Bold)
                                Text("${formatClockForDisplay(candidate.depart_ts)} · ${candidate.origin} → ${candidate.destination} · $${"%.2f".format(candidate.price)}")
                                Text("${candidate.seats_left} seats left · ${candidate.terminal}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { showRebookingDialog = false }) { Text("Keep comparing") } },
        )
    }
}

@Composable
private fun ItineraryLine(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
        Text(value, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1.4f), maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

private fun durationLabel(minutes: Int): String = when {
    minutes <= 0 -> "—"
    minutes < 60 -> "${minutes}m"
    else -> "${minutes / 60}h ${minutes % 60}m"
}

@Composable
private fun JourneyBottomBar(
    selected: String,
    onExplore: () -> Unit,
    onOrders: () -> Unit,
    onProfile: () -> Unit,
) {
    NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
        NavigationBarItem(
            selected = selected == "explore",
            onClick = onExplore,
            icon = { Icon(Icons.Default.Home, contentDescription = null) },
            label = { Text("Explore") },
            modifier = Modifier.testTag("nav_explore"),
        )
        NavigationBarItem(
            selected = selected == "trips",
            onClick = onOrders,
            icon = { Icon(Icons.Default.ConfirmationNumber, contentDescription = null) },
            label = { Text("My trips") },
            modifier = Modifier.testTag("nav_orders"),
        )
        NavigationBarItem(
            selected = selected == "profile",
            onClick = onProfile,
            icon = { Icon(Icons.Default.Person, contentDescription = null) },
            label = { Text("My") },
            modifier = Modifier.testTag("nav_travel_profile"),
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TravelProfileScreen(
    orders: List<TicketOrder>,
    profile: TravelerProfile?,
    onSave: (TravelerProfile) -> Unit,
    onExplore: () -> Unit,
    onOrders: () -> Unit,
) {
    var travelerName by remember(profile) { mutableStateOf(profile?.name.orEmpty()) }
    var documentType by remember(profile) { mutableStateOf(profile?.document_type ?: "passport") }
    var documentNumber by remember(profile) { mutableStateOf(profile?.document_number.orEmpty()) }
    var contactEmail by remember(profile) { mutableStateOf(profile?.contact_email.orEmpty()) }
    var seatPreference by remember(profile) { mutableStateOf(profile?.seat_preference ?: "no_preference") }
    var baggagePreference by remember(profile) { mutableStateOf(profile?.baggage_preference ?: "cabin_bag") }
    var loyaltyLabel by remember(profile) { mutableStateOf(profile?.loyalty_label.orEmpty()) }
    val valid = travelerName.isNotBlank() && TravelDocumentPolicy.valid(documentType, documentNumber) && contactEmail.matches(Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$"))
    val completed = orders.count { it.journey_status == "completed" }
    val upcoming = orders.count { it.journey_status in setOf("upcoming", "disrupted") }
    val destinations = orders.map(TicketOrder::destination).distinct()
    val historicalTraveler = orders.firstOrNull { it.passenger.isNotBlank() }?.passenger.orEmpty()
    Scaffold(
        modifier = Modifier.testTag("screen_travel_profile"),
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            JourneyBottomBar(selected = "profile", onExplore = onExplore, onOrders = onOrders, onProfile = {})
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                WorldAppHeader(
                    eyebrow = "Travel profile",
                    title = "Your journeys",
                    subtitle = "Defaults reduce repetitive booking work without hiding what will be submitted.",
                    trailing = {
                        Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer) {
                            Icon(Icons.Default.Person, contentDescription = null, modifier = Modifier.padding(12.dp))
                        }
                    },
                )
            }
            item {
                WorldSurfaceCard(Modifier.fillMaxWidth()) {
                    Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                        TravelMetric("Upcoming", upcoming.toString())
                        TravelMetric("Completed", completed.toString())
                        TravelMetric("Places", destinations.size.toString())
                    }
                }
            }
            item {
                WorldSurfaceCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Booking defaults", style = MaterialTheme.typography.titleLarge)
                        OutlinedTextField(
                            value = travelerName,
                            onValueChange = { travelerName = it },
                            label = { Text("Traveler name") },
                            placeholder = { Text(historicalTraveler.ifBlank { "Name on travel document" }) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().testTag("input_default_traveler"),
                        )
                        Text("Seat preference", style = MaterialTheme.typography.labelLarge)
                        Row(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                            listOf("no_preference", "window", "aisle", "quiet").forEach { preference ->
                                FilterChip(
                                    selected = seatPreference == preference,
                                    onClick = { seatPreference = preference },
                                    label = { Text(preference.replace('_', ' ').replaceFirstChar { it.uppercase() }) },
                                )
                            }
                        }
                        Text("Travel document", style = MaterialTheme.typography.labelLarge)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf("passport" to "Passport", "national_id" to "National ID").forEach { (value, label) ->
                                FilterChip(selected = documentType == value, onClick = { documentType = value }, label = { Text(label) }, modifier = Modifier.testTag("profile_document_$value"))
                            }
                        }
                        OutlinedTextField(value = documentNumber, onValueChange = { documentNumber = TravelDocumentPolicy.normalize(it) }, label = { Text("Full document number") }, supportingText = { Text("Enter a complete passport or national ID number") }, modifier = Modifier.fillMaxWidth().testTag("input_profile_document_number"))
                        OutlinedTextField(value = contactEmail, onValueChange = { contactEmail = it.take(120) }, label = { Text("Contact email") }, modifier = Modifier.fillMaxWidth().testTag("input_profile_contact"))
                        Text("Baggage preference", style = MaterialTheme.typography.labelLarge)
                        Row(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                            listOf("personal_item", "cabin_bag", "checked_bag").forEach { baggage -> FilterChip(selected = baggagePreference == baggage, onClick = { baggagePreference = baggage }, label = { Text(baggage.replace('_', ' ')) }, modifier = Modifier.testTag("profile_baggage_$baggage")) }
                        }
                        OutlinedTextField(value = loyaltyLabel, onValueChange = { loyaltyLabel = it.take(40) }, label = { Text("Loyalty program (optional)") }, supportingText = { Text("Label only; no fabricated balance or tier") }, modifier = Modifier.fillMaxWidth().testTag("input_profile_loyalty"))
                        Button(
                            enabled = valid,
                            onClick = { onSave(TravelerProfile(name = travelerName.trim(), document_type = documentType, document_number = TravelDocumentPolicy.normalize(documentNumber), document_last4 = TravelDocumentPolicy.last4(documentNumber), contact_email = contactEmail.trim(), seat_preference = seatPreference, baggage_preference = baggagePreference, loyalty_label = loyaltyLabel.trim())) },
                            modifier = Modifier.fillMaxWidth().testTag("btn_save_traveler_profile"),
                        ) { Text(if (profile == null) "Save traveler" else "Update traveler") }
                        Text(
                            "The booking review always shows these values before an order is created.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            if (destinations.isNotEmpty()) {
                item {
                    WorldSurfaceCard(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Travel footprint", style = MaterialTheme.typography.titleLarge)
                            destinations.take(5).forEach { destination ->
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(destination)
                                    Text("${orders.count { it.destination == destination }} trip(s)", color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TravelMetric(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun FareLine(label: String, value: String, emphasized: Boolean = false) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(
            label,
            style = if (emphasized) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyMedium,
            color = if (emphasized) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            value,
            style = if (emphasized) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyMedium,
            fontWeight = if (emphasized) FontWeight.Bold else FontWeight.Normal,
        )
    }
}

private fun statusLabel(trip: Trip): String = when {
    trip.service_status == "cancelled" -> "Cancelled"
    trip.delay_min > 0 && trip.service_status == "scheduled" -> "Delayed +${trip.delay_min} min"
    else -> trip.service_status.replaceFirstChar { it.uppercase() }
}

internal fun ticketConfirmationNumber(orderHandle: String, orderId: String): String {
    val source = orderHandle.ifBlank { orderId }
    val token = source.hashCode().toUInt().toString(16).padStart(8, '0').takeLast(8).uppercase()
    return "TR-$token"
}

private fun journeyStatusLabel(status: String): String = when (status) {
    "upcoming" -> "Upcoming"
    "in_progress" -> "In progress"
    "completed" -> "Completed"
    "disrupted" -> "Disrupted"
    else -> status.replace('_', ' ').replaceFirstChar { it.titlecase() }
}

private fun paymentStatusLabel(status: String): String = when (status) {
    "rebooking_pending" -> "Fare adjustment pending"
    "pending_payment" -> "Payment due"
    "paid" -> "Paid"
    "refund_pending" -> "Refund processing"
    "refunded" -> "Refunded"
    "cancelled" -> "Cancelled before payment"
    else -> status.replace('_', ' ').replaceFirstChar { it.titlecase() }
}

private fun seatPreferenceLabel(value: String): String = when (value) {
    "window" -> "Window requested"
    "aisle" -> "Aisle requested"
    "quiet" -> "Quiet area requested"
    else -> "No preference"
}

private fun baggageSelectionLabel(value: String): String = when (value) {
    "personal_item" -> "Personal item"
    "checked_bag" -> "Checked bag requested"
    else -> "Cabin bag included"
}

private val timeFormatter = DateTimeFormatter.ofPattern("MMM d, yyyy · HH:mm")
private val clockFormatter = DateTimeFormatter.ofPattern("HH:mm")
private val dateFormatter = DateTimeFormatter.ofPattern("EEE, MMM d")

internal fun formatTimeForDisplay(epochMs: Long, zoneId: ZoneId = ZoneId.systemDefault()): String =
    timeFormatter.withZone(zoneId).format(Instant.ofEpochMilli(epochMs))

private fun formatClockForDisplay(epochMs: Long): String =
    clockFormatter.withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(epochMs))

private fun formatDateForDisplay(epochMs: Long): String =
    dateFormatter.withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(epochMs))

private fun formatDuration(minutes: Int): String = when {
    minutes < 60 -> "${minutes}m"
    minutes % 60 == 0 -> "${minutes / 60}h"
    else -> "${minutes / 60}h ${minutes % 60}m"
}


@Composable
@OptIn(ExperimentalMaterial3Api::class)
private fun FlightWatchesScreen(
    inventory: List<Trip>, watched: Set<String>, onBack: () -> Unit, onToggle: (Trip, Boolean) -> Unit,
    onOpen: (Trip) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var subscribedOnly by rememberSaveable { mutableStateOf(true) }
    val flights = inventory.filter { it.mode == "flight" && (!subscribedOnly || it.trip_id in watched) &&
        it.matchesKeywordSearch(query) }
        .sortedWith(compareBy<Trip> { it.trip_id !in watched }.thenBy { it.depart_ts })
    Scaffold(topBar = { TopAppBar(title = { Text("My subscriptions") }, navigationIcon = {
        IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") }
    }) }, modifier = Modifier.testTag("ticket_screen_flight_watches")) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = androidx.compose.foundation.layout.PaddingValues(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item { WorldAppHeader(eyebrow = "Roam · Flight updates", title = "Follow the journey",
                subtitle = "${watched.size} followed flights · changes arrive as notifications") }
            item { Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = subscribedOnly, onClick = { subscribedOnly = true }, label = { Text("My subscriptions") })
                FilterChip(selected = !subscribedOnly, onClick = { subscribedOnly = false }, label = { Text("Find a flight") })
            } }
            item { OutlinedTextField(value = query, onValueChange = { query = it }, label = { Text("Flight number or city") }, modifier = Modifier.fillMaxWidth()) }
            if (flights.isEmpty()) item { Text(if (subscribedOnly) "No followed flights yet. Find a flight to receive updates." else "No matching flights") }
            items(flights, key = { it.trip_id }) { trip ->
                WorldSurfaceCard(Modifier.fillMaxWidth().testTag("watched_flight_${trip.trip_id}"), onClick = { onOpen(trip) }) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically) {
                            Column {
                                Text(trip.carrier, style = MaterialTheme.typography.titleMedium)
                                Text("${trip.trip_id} · ${formatDateForDisplay(trip.depart_ts)}", style = MaterialTheme.typography.bodySmall)
                            }
                            WorldStatusPill(statusLabel(trip), WorldStatusTone.NEUTRAL)
                        }
                        Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                            JourneyEndpoint(formatClockForDisplay(TicketWorldPolicy.effectiveDepartAt(trip.depart_ts, trip.delay_min)),
                                placeCode(trip.origin), trip.origin, Alignment.Start)
                            Icon(Icons.Default.Flight, contentDescription = null, modifier = Modifier.padding(top = 14.dp))
                            JourneyEndpoint(formatClockForDisplay(TicketWorldPolicy.effectiveArriveAt(trip.arrive_ts, trip.delay_min)),
                                placeCode(trip.destination), trip.destination, Alignment.End)
                        }
                        Text("Arrival terminal: ${trip.arrival_terminal.ifBlank { "Not announced" }}", style = MaterialTheme.typography.bodySmall)
                        Text("View flight details →", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
                        OutlinedButton(onClick = { onToggle(trip, trip.trip_id !in watched) },
                            modifier = Modifier.testTag("btn_follow_${trip.trip_id}")) {
                            Text(if (trip.trip_id in watched) "Unfollow flight" else "Follow flight")
                        }
                    }
                }
            }
        }
    }
}

private fun canCancelTicket(order: TicketOrder): Boolean = order.status != "paid" || order.journey_status == "disrupted" || FlightFarePolicy.saved(order.fare_quote_json)?.fare?.refundable != false
