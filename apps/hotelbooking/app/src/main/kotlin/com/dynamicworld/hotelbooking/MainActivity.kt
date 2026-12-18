package com.dynamicworld.hotelbooking

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Apartment
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.Map
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.ReceiptLong
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setText
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dynamicworld.hotelbooking.database.AppDatabase
import com.dynamicworld.hotelbooking.database.entities.Hotel
import com.dynamicworld.hotelbooking.database.entities.Booking
import com.dynamicworld.hotelbooking.database.entities.HotelReview
import com.dynamicworld.hotelbooking.database.entities.HotelMapState
import com.dynamicworld.hotelbooking.database.entities.RoomOffer
import com.dynamicworld.hotelbooking.domain.HotelCancellationQuote
import com.dynamicworld.hotelbooking.domain.HotelStaySummary
import com.dynamicworld.hotelbooking.domain.RoomStayProjection
import com.dynamicworld.hotelbooking.media.HotelMediaCatalog
import com.dynamicworld.hotelbooking.ui.HotelBookingViewModel
import com.dynamicworld.designsystem.WorldAppHeader
import com.dynamicworld.designsystem.WorldAppKind
import com.dynamicworld.designsystem.WorldEmptyState
import com.dynamicworld.designsystem.WorldNoticeCard
import com.dynamicworld.designsystem.WorldSectionHeader
import com.dynamicworld.designsystem.WorldStatusPill
import com.dynamicworld.designsystem.WorldStatusTone
import com.dynamicworld.designsystem.WorldSurfaceCard
import com.dynamicworld.designsystem.WorldTheme
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val database = AppDatabase.getDatabase(this)
        val viewModel = androidx.lifecycle.ViewModelProvider(
            this,
            object : androidx.lifecycle.ViewModelProvider.Factory {
                override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T {
                    @Suppress("UNCHECKED_CAST")
                    return HotelBookingViewModel(application, database) as T
                }
            },
        )[HotelBookingViewModel::class.java]

        setContent {
            WorldTheme(WorldAppKind.TRAVEL) {
                HotelBookingApp(viewModel)
            }
        }
    }
}

@Composable
@OptIn(ExperimentalComposeUiApi::class)
fun HotelBookingApp(viewModel: HotelBookingViewModel) {
    val context = LocalContext.current
    val uiState by viewModel.uiState.collectAsState()
    val systemState by viewModel.systemState.collectAsState()
    val currentInventoryCity = if (systemState.locationAvailable) {
        viewModel.currentLocationFilter()
    } else {
        ""
    }
    val locationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { viewModel.refreshLocationPermission() }
    var currentScreen by rememberSaveable { mutableStateOf("hotel_list") }
    var hotelDetailOrigin by rememberSaveable { mutableStateOf("hotel_list") }
    val priceAlertScope = rememberCoroutineScope()
    var priceAlertsOpen by remember { mutableStateOf(false) }
    var priceAlertSpec by remember { mutableStateOf<org.json.JSONObject?>(null) }
    val alertSource = remember { com.dynamicworld.hotelbooking.domain.HotelAlertSource(context) }
    val changeFavorite = com.dynamicworld.pricealerts.rememberFavoriteActions(alertSource)
    val openFavorite: (org.json.JSONObject) -> Unit = { spec ->
        priceAlertScope.launch {
            val db = com.dynamicworld.hotelbooking.database.AppDatabase.getDatabase(context)
            val room = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { db.roomOfferDao().getById(spec.getString("offer_id")) }
            val hotel = room?.let { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { db.hotelDao().getById(it.hotel_id) } }
            if (hotel != null) {
                if (spec.optString("start_date").isNotBlank()) viewModel.setCheckInDate(spec.getString("start_date"))
                if (spec.optString("end_date").isNotBlank()) viewModel.setCheckOutDate(spec.getString("end_date"))
                viewModel.setNumRooms(spec.getInt("quantity")); viewModel.setNumGuests(spec.getInt("guests"))
                viewModel.selectHotel(hotel, room.room_id)
                hotelDetailOrigin = if (currentScreen == "favorites") "favorites" else "hotel_list"; currentScreen = "hotel_detail"
            } else Toast.makeText(context, "This room is no longer available", Toast.LENGTH_LONG).show()
        }
    }
    com.dynamicworld.pricealerts.PriceAlertsMenu(alertSource, priceAlertsOpen, { priceAlertsOpen = false }, initialSpec = priceAlertSpec, onOpen = openFavorite)
    var selectedBookingId by rememberSaveable { mutableStateOf<Long?>(null) }
    var bookingSubmitInFlight by remember { mutableStateOf(false) }
    var pendingAlertHotelId by rememberSaveable { mutableStateOf<Long?>(null) }
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        pendingAlertHotelId?.let { hotelId ->
            if (granted) viewModel.setHotelAlerts(hotelId, true)
            else Toast.makeText(context, "Allow notifications to enable hotel alerts.", Toast.LENGTH_LONG).show()
        }
        pendingAlertHotelId = null
    }

    LaunchedEffect(uiState.resetGeneration) {
        if (uiState.resetGeneration >= 0L) {
            currentScreen = "hotel_list"
            hotelDetailOrigin = "hotel_list"
            selectedBookingId = null
            bookingSubmitInFlight = false
        }
    }

    if (priceAlertsOpen && priceAlertSpec == null) return
    if (currentScreen == "favorites") {
        com.dynamicworld.pricealerts.SavedItemsScreen(alertSource, { currentScreen = "account" }, openFavorite,
            artwork = { offer -> uiState.hotelDirectory.firstOrNull { it.hotel_id.toString() == offer.optString("favorite_id") }?.let { HotelPhoto(it, Modifier.fillMaxSize().clip(RoundedCornerShape(12.dp))) } })
        return
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            // Android 17 enforces edge-to-edge. Keep scrollable product
            // content and actionable chrome out of status/navigation bars;
            // image-led detail pages still draw a full-width hero inside the
            // safe application viewport.
            .systemBarsPadding()
            .semantics { testTagsAsResourceId = true },
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = if (systemState.networkAvailable) 0.dp else 88.dp, bottom = if (currentScreen in setOf("hotel_list", "booking_list", "account")) 80.dp else 0.dp),
        ) {
            when (currentScreen) {
            "account" -> Column(Modifier.fillMaxSize().padding(18.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text("My account", style = MaterialTheme.typography.headlineMedium)
                com.dynamicworld.pricealerts.FavoritesAccountEntry { currentScreen = "favorites" }
                TextButton(onClick = { viewModel.loadBookings(); currentScreen = "booking_list" }) { Text("My bookings") }
                if (uiState.alertHotelIds.isNotEmpty()) TextButton(onClick = { currentScreen = "hotel_subscriptions" }) { Text("Hotel updates") }
            }
            "hotel_list" -> HotelListScreen(
                hotels = uiState.hotels,
                inventoryLoaded = uiState.hotelDirectory.isNotEmpty(),
                staySummaries = uiState.hotelStaySummaries,
                locationFilter = uiState.locationFilter,
                checkInDate = uiState.checkInDate,
                checkOutDate = uiState.checkOutDate,
                numGuests = uiState.numGuests,
                currentLocationAvailable = systemState.locationEnabled && (
                    !systemState.locationPermission.granted ||
                        (systemState.locationAvailable && currentInventoryCity.isNotBlank())
                    ),
                currentLocationLabel = when {
                    !systemState.locationEnabled -> "Location disabled"
                    !systemState.locationPermission.granted -> "Permission required"
                    !systemState.locationAvailable -> "Location fix unavailable"
                    currentInventoryCity.isBlank() -> "No stays near current location"
                    else -> currentInventoryCity
                },
                onUseCurrentLocation = {
                    if (systemState.locationPermission.granted) {
                        viewModel.filterByLocation(currentInventoryCity)
                    } else {
                        locationPermissionLauncher.launch(
                            arrayOf(
                                Manifest.permission.ACCESS_FINE_LOCATION,
                                Manifest.permission.ACCESS_COARSE_LOCATION,
                            ),
                        )
                    }
                },
                onFilterChange = { viewModel.filterByLocation(it) },
                onCheckInChange = viewModel::setCheckInDate,
                onCheckOutChange = viewModel::setCheckOutDate,
                onNumGuestsChange = viewModel::setNumGuests,
                onHotelClick = { hotel ->
                    viewModel.selectHotel(hotel)
                    bookingSubmitInFlight = false
                    hotelDetailOrigin = "hotel_list"
                    currentScreen = "hotel_detail"
                },
                onViewBookings = {
                    viewModel.loadBookings()
                    currentScreen = "booking_list"
                },
                onOpenSavedMap = { currentScreen = "saved_map" },
                onOpenSubscriptions = { currentScreen = "favorites" },
            )
            "hotel_subscriptions" -> HotelSubscriptionsScreen(
                hotels = uiState.hotelDirectory.filter { it.hotel_id in uiState.alertHotelIds },
                onBack = { currentScreen = "hotel_list" },
                onOpen = { hotel ->
                    viewModel.selectHotel(hotel)
                    hotelDetailOrigin = "hotel_subscriptions"
                    currentScreen = "hotel_detail"
                },
                onUnfollow = { viewModel.setHotelAlerts(it.hotel_id, false) },
            )
            "hotel_detail" -> HotelDetailScreen(
                hotel = uiState.selectedHotel,
                checkInDate = uiState.checkInDate,
                checkOutDate = uiState.checkOutDate,
                numGuests = uiState.numGuests,
                numRooms = uiState.numRooms,
                onCheckInChange = { viewModel.setCheckInDate(it) },
                onCheckOutChange = { viewModel.setCheckOutDate(it) },
                onNumGuestsChange = { viewModel.setNumGuests(it) },
                onNumRoomsChange = { viewModel.setNumRooms(it) },
                onBookNow = {
                    viewModel.prepareBookingReview { ready ->
                        if (ready) currentScreen = "booking_form"
                    }
                },
                isSaved = uiState.selectedHotel?.hotel_id in uiState.savedHotelIds,
                onToggleSaved = { uiState.selectedHotel?.hotel_id?.let { changeFavorite(it.toString(), it in uiState.savedHotelIds) } },
                onPriceAlerts = {
                    priceAlertSpec = org.json.JSONObject().put("offer_id", uiState.selectedRoomId)
                        .put("start_date", uiState.checkInDate).put("end_date", uiState.checkOutDate)
                        .put("quantity", uiState.numRooms ?: 1).put("guests", uiState.numGuests ?: 1)
                    priceAlertsOpen = true
                },
                alertsEnabled = uiState.selectedHotel?.hotel_id in uiState.alertHotelIds,
                onAlertsChange = { enabled -> uiState.selectedHotel?.hotel_id?.let { hotelId ->
                    if (enabled && Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(
                            context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                        pendingAlertHotelId = hotelId
                        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else if (enabled && !EffectEmitter.updatesEnabled(context)) {
                        context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
                    } else {
                        viewModel.setHotelAlerts(hotelId, enabled)
                    }
                } },
                reviews = uiState.selectedHotelReviews,
                roomOffers = uiState.roomOffers,
                roomStayProjections = uiState.roomStayProjections,
                selectedRoomId = uiState.selectedRoomId,
                onSelectRoom = viewModel::selectRoom,
                onOpenGallery = { currentScreen = "hotel_gallery" },
                onOpenReviews = { currentScreen = "hotel_reviews" },
                onBack = {
                    bookingSubmitInFlight = false
                    viewModel.backToHotelList()
                    currentScreen = hotelDetailOrigin
                }
            )
            "hotel_gallery" -> HotelGalleryScreen(
                hotel = uiState.selectedHotel,
                onBack = { currentScreen = "hotel_detail" },
            )
            "hotel_reviews" -> HotelReviewsScreen(
                hotel = uiState.selectedHotel,
                reviews = uiState.selectedHotelReviews,
                onBack = { currentScreen = "hotel_detail" },
            )
            "booking_form" -> BookingFormScreen(
                hotel = uiState.selectedHotel,
                checkInDate = uiState.checkInDate,
                checkOutDate = uiState.checkOutDate,
                numGuests = uiState.numGuests,
                numRooms = uiState.numRooms,
                selectedRoom = uiState.roomOffers.firstOrNull { it.room_id == uiState.selectedRoomId },
                averageNightlyRate = uiState.bookingQuote?.averageNightlyRate
                    ?: uiState.roomStayProjections[uiState.selectedRoomId]?.averageNightlyRate,
                totalPrice = uiState.bookingQuote?.totalPrice ?: viewModel.calculateTotalPrice(),
                bookingError = uiState.bookingSubmitError,
                guestName = uiState.draftGuestName,
                guestPhone = uiState.draftGuestPhone,
                guestEmail = uiState.draftGuestEmail,
                specialRequests = uiState.draftSpecialRequests,
                passportNumber = uiState.draftPassportNumber,
                customerDob = uiState.draftCustomerDob,
                occupation = uiState.draftOccupation,
                loyaltyId = uiState.draftLoyaltyId,
                submitInFlight = bookingSubmitInFlight,
                onDraftChange = viewModel::updateBookingDraft,
                onConfirm = { name, phone, email, requests, passport, dob, job, loyalty ->
                    if (bookingSubmitInFlight) return@BookingFormScreen
                    bookingSubmitInFlight = true
                    viewModel.createBooking(name, phone, email, requests, passport, dob, job, loyalty) { booking ->
                        bookingSubmitInFlight = false
                        if (booking != null) {
                            viewModel.loadBookings()
                            currentScreen = "booking_list"
                            context.startActivity(
                                Intent().setComponent(ComponentName(
                                    "com.dynamicworld.payment",
                                    "com.dynamicworld.payment.MainActivity",
                                )).putExtra("order_handle", booking.order_handle)
                            )
                        }
                    }
                },
                onBack = {
                    bookingSubmitInFlight = false
                    currentScreen = "hotel_detail"
                }
            )
            "booking_list" -> BookingListScreen(
                bookings = uiState.bookings,
                hotels = uiState.hotelDirectory,
                logicalTimeMs = uiState.logicalTimeMs,
                viewModel = viewModel,
                onPay = { booking ->
                    viewModel.preparePaymentReview {
                        context.startActivity(
                            Intent().setComponent(ComponentName(
                                "com.dynamicworld.payment",
                                "com.dynamicworld.payment.MainActivity",
                            )).putExtra("order_handle", booking.order_handle)
                        )
                    }
                },
                onOpenDetail = { booking ->
                    selectedBookingId = booking.booking_id
                    currentScreen = "booking_detail"
                },
                onBack = { currentScreen = "hotel_list" }
            )
            "booking_detail" -> {
                // The selected identity survives navigation; status, payment,
                // and refund facts always come from the current Room flow.
                val booking = uiState.bookings.firstOrNull { it.booking_id == selectedBookingId }
                if (booking == null) {
                    currentScreen = "booking_list"
                } else {
                    BookingDetailScreen(
                        booking = booking,
                        hotel = uiState.hotelDirectory.find { it.hotel_id == booking.hotel_id },
                        onBack = { currentScreen = "booking_list" },
                        onShareReference = {
                            val share = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(
                                    Intent.EXTRA_TEXT,
                                    "Stay confirmation ${bookingConfirmationNumber(booking.order_handle, booking.booking_id)}\n" +
                                        "${uiState.hotelDirectory.find { it.hotel_id == booking.hotel_id }?.name ?: "Your stay"}\n" +
                                        "${formatStayDate(booking.check_in_date)} – ${formatStayDate(booking.check_out_date)}",
                                )
                            }
                            context.startActivity(Intent.createChooser(share, "Share stay details"))
                        },
                    )
                }
            }
            "saved_map" -> SavedHotelMapScreen(
                hotels = uiState.hotelDirectory,
                savedHotelIds = uiState.savedHotelIds,
                mapState = uiState.mapState,
                checkInDate = uiState.checkInDate,
                checkOutDate = uiState.checkOutDate,
                staySummaries = uiState.hotelStaySummaries,
                onBack = { currentScreen = "hotel_list" },
                onOpenHotel = { hotel ->
                    viewModel.selectHotel(hotel)
                    hotelDetailOrigin = "saved_map"
                    currentScreen = "hotel_detail"
                },
                onToggleSaved = { changeFavorite(it.toString(), it in uiState.savedHotelIds) },
                onMapStateChange = viewModel::updateMapState,
            )
            }
        }

        if (currentScreen in setOf("hotel_list", "booking_list", "account")) NavigationBar(Modifier.align(Alignment.BottomCenter)) {
            NavigationBarItem(currentScreen == "hotel_list", { currentScreen = "hotel_list" }, icon = { Icon(Icons.Default.Home, null) }, label = { Text("Explore") })
            NavigationBarItem(currentScreen == "booking_list", { viewModel.loadBookings(); currentScreen = "booking_list" }, icon = { Icon(Icons.Default.ReceiptLong, null) }, label = { Text("Trips") })
            NavigationBarItem(currentScreen == "account", { currentScreen = "account" }, icon = { Icon(Icons.Default.Person, null) }, label = { Text("My") }, modifier = Modifier.testTag("nav_hotel_account"))
        }
        AnimatedVisibility(
            visible = !systemState.networkAvailable,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .testTag("overlay_no_network")
        ) {
            NoNetworkOverlay()
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HotelListScreen(
    hotels: List<Hotel>,
    inventoryLoaded: Boolean,
    staySummaries: Map<Long, HotelStaySummary>,
    locationFilter: String,
    checkInDate: String,
    checkOutDate: String,
    numGuests: Int?,
    currentLocationAvailable: Boolean,
    currentLocationLabel: String,
    onUseCurrentLocation: () -> Unit,
    onFilterChange: (String) -> Unit,
    onCheckInChange: (String) -> Unit,
    onCheckOutChange: (String) -> Unit,
    onNumGuestsChange: (Int?) -> Unit,
    onHotelClick: (Hotel) -> Unit,
    onViewBookings: () -> Unit,
    onOpenSavedMap: () -> Unit,
    onOpenSubscriptions: () -> Unit,
) {
    val stayCheckIn = runCatching { LocalDate.parse(checkInDate) }.getOrElse { LocalDate.now().plusDays(1) }
    val stayCheckOut = runCatching { LocalDate.parse(checkOutDate) }.getOrElse { stayCheckIn.plusDays(1) }
    val stayGuests = numGuests?.coerceAtLeast(1) ?: 2
    val stayNights = ChronoUnit.DAYS.between(stayCheckIn, stayCheckOut).coerceAtLeast(1)
    var destinationDraft by remember(locationFilter) { mutableStateOf(locationFilter) }
    var sortMode by remember { mutableStateOf("recommended") }
    val displayedHotels = remember(hotels, staySummaries, sortMode) {
        when (sortMode) {
            "price" -> hotels.sortedWith(
                compareBy<Hotel> { staySummaries[it.hotel_id]?.fromTotalPerRoom ?: Double.MAX_VALUE }
                    .thenByDescending { it.rating }
            )
            else -> hotels.sortedWith(compareByDescending<Hotel> { it.rating }.thenBy { it.hotel_id })
        }
    }
    var showStayDatePicker by remember { mutableStateOf(false) }
    var selectingCheckout by remember { mutableStateOf(false) }
    val pickerTargetDate = if (selectingCheckout) stayCheckOut else stayCheckIn
    val stayDatePickerState = key(pickerTargetDate) {
        rememberDatePickerState(
            initialSelectedDateMillis = pickerTargetDate
                .atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli(),
        )
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, top = 18.dp, end = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            WorldAppHeader(
                eyebrow = "Stay",
                title = "Find your next stay",
                subtitle = when {
                    hotels.isNotEmpty() -> "Live rates and availability for ${hotels.size} properties"
                    locationFilter.isNotBlank() -> "No matching stays for $locationFilter"
                    inventoryLoaded -> "No bookable stays for these dates"
                    else -> "Hotel market is syncing"
                },
                trailing = {
                    Row {
                        IconButton(onClick = onOpenSavedMap, modifier = Modifier.testTag("btn_saved_hotel_map")) {
                            Icon(Icons.Default.Map, contentDescription = "Map")
                        }
                        FilledTonalButton(
                            onClick = onViewBookings,
                            modifier = Modifier.testTag("btn_view_bookings"),
                        ) {
                            Icon(Icons.Default.ReceiptLong, contentDescription = "My bookings")
                            Spacer(Modifier.width(6.dp))
                            Text("Trips")
                        }
                    }
                },
            )
        }
        item {
            OutlinedTextField(
                value = destinationDraft,
                onValueChange = { destinationDraft = it },
                placeholder = { Text("City, neighborhood, or hotel") },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                singleLine = true,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth().testTag("input_location_filter"),
            )
        }
        item {
            OutlinedButton(
                onClick = onUseCurrentLocation,
                enabled = currentLocationAvailable,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth().testTag("btn_use_current_location"),
            ) {
                Icon(Icons.Default.MyLocation, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(if (currentLocationAvailable) "Use current location · $currentLocationLabel" else currentLocationLabel)
            }
        }
        item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surface,
                    modifier = Modifier.weight(1f).clickable {
                        selectingCheckout = false
                        showStayDatePicker = true
                    }.testTag("btn_stay_check_in"),
                ) {
                    Column(Modifier.padding(horizontal = 13.dp, vertical = 11.dp)) {
                        Text("Check-in", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(stayCheckIn.format(java.time.format.DateTimeFormatter.ofPattern("MMM d")), style = MaterialTheme.typography.titleMedium)
                    }
                }
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surface,
                    modifier = Modifier.weight(1f).clickable {
                        selectingCheckout = true
                        showStayDatePicker = true
                    }.testTag("btn_stay_check_out"),
                ) {
                    Column(Modifier.padding(horizontal = 13.dp, vertical = 11.dp)) {
                        Text("Check-out", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(stayCheckOut.format(java.time.format.DateTimeFormatter.ofPattern("MMM d")), style = MaterialTheme.typography.titleMedium)
                    }
                }
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surface,
                    modifier = Modifier.weight(1.05f).clickable {
                        onNumGuestsChange(if (stayGuests >= 4) 1 else stayGuests + 1)
                    }.testTag("btn_stay_guests"),
                ) {
                    Column(Modifier.padding(horizontal = 13.dp, vertical = 11.dp)) {
                        Text("Guests", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("$stayGuests guest${if (stayGuests == 1) "" else "s"}", style = MaterialTheme.typography.titleMedium)
                    }
                }
            }
        }
        item {
            Button(
                onClick = { onFilterChange(destinationDraft.trim()) },
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth().height(52.dp).testTag("btn_search_stays"),
            ) {
                Icon(Icons.Default.Search, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("Search stays")
            }
        }
        if (hotels.isEmpty()) {
            item {
                WorldSurfaceCard(Modifier.fillMaxWidth()) {
                    WorldEmptyState(
                        symbol = "⌂",
                        title = when {
                            locationFilter.isNotBlank() -> "No stays found"
                            inventoryLoaded -> "No stays for these dates"
                            else -> "Hotel market is syncing"
                        },
                        body = if (locationFilter.isBlank()) {
                            if (inventoryLoaded) {
                                "Try different dates or guests."
                            } else {
                                "We couldn't load stays right now. Check your connection and try again."
                            }
                        } else {
                            "Try another destination or adjust your dates."
                        },
                    )
                }
            }
        } else {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text(if (locationFilter.isBlank()) "Available stays" else "Stays in $locationFilter", style = MaterialTheme.typography.titleLarge)
                        WorldStatusPill("${displayedHotels.size} found", WorldStatusTone.NEUTRAL)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = sortMode == "recommended",
                            onClick = { sortMode = "recommended" },
                            label = { Text("Recommended") },
                            modifier = Modifier.testTag("sort_stays_recommended"),
                        )
                        FilterChip(
                            selected = sortMode == "price",
                            onClick = { sortMode = "price" },
                            label = { Text("Lowest price") },
                            modifier = Modifier.testTag("sort_stays_price"),
                        )
                    }
                }
            }
            itemsIndexed(displayedHotels, key = { _, hotel -> hotel.hotel_id }) { index, hotel ->
                HotelRow(hotel, index, stayNights, staySummaries[hotel.hotel_id], onHotelClick)
            }
        }
    }
    if (showStayDatePicker) {
        val confirmStayDate = {
            stayDatePickerState.selectedDateMillis?.let { selected ->
                val date = java.time.Instant.ofEpochMilli(selected).atZone(java.time.ZoneOffset.UTC).toLocalDate()
                if (selectingCheckout) {
                    onCheckOutChange((if (date.isAfter(stayCheckIn)) date else stayCheckIn.plusDays(1)).toString())
                } else {
                    onCheckInChange(date.toString())
                    if (!stayCheckOut.isAfter(date)) onCheckOutChange(date.plusDays(1).toString())
                }
            }
            showStayDatePicker = false
        }
        DatePickerDialog(
            onDismissRequest = { showStayDatePicker = false },
            confirmButton = {
                Text(
                    "Done",
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier
                    .testTag("btn_confirm_stay_date")
                    .clickable(onClick = confirmStayDate)
                    .semantics {
                        contentDescription = "Confirm stay date"
                        role = Role.Button
                    }
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                )
            },
            dismissButton = {
                Text(
                    "Cancel",
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier
                        .clickable { showStayDatePicker = false }
                        .semantics {
                            contentDescription = "Cancel stay date"
                            role = Role.Button
                        }
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                )
            },
        ) { DatePicker(state = stayDatePickerState) }
    }
}

@Composable
private fun NoNetworkOverlay() {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.errorContainer,
        shape = RoundedCornerShape(14.dp),
        shadowElevation = 4.dp,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(Icons.Default.WifiOff, contentDescription = null, modifier = Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onErrorContainer)
            Column {
                Text("Stays are offline", style = MaterialTheme.typography.titleSmall)
                Text(
                    "Saved trips remain available. Rates, availability, and new bookings need a network.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
            }
        }
    }
}

@Composable
fun HotelRow(
    hotel: Hotel,
    index: Int,
    stayNights: Long,
    staySummary: HotelStaySummary?,
    onClick: (Hotel) -> Unit,
) {
    val amenities = hotel.amenityNames()
    val distance = amenities.firstOrNull { it.contains("km", ignoreCase = true) }
    val breakfastIncluded = amenities.any { it.contains("Breakfast", ignoreCase = true) }
    val freeCancellation = amenities.any { it.contains("Free cancellation", ignoreCase = true) }
    WorldSurfaceCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("hotel_row_$index"),
        onClick = { onClick(hotel) },
    ) {
        Column {
            Box(
                modifier = Modifier.fillMaxWidth().height(126.dp)
                    .background(hotelHeroColor(index)),
            ) {
                HotelPhoto(hotel = hotel, modifier = Modifier.fillMaxSize())
                WorldStatusPill(
                    text = when {
                        staySummary == null -> "Checking dates"
                        staySummary.availableUnits > 0 -> "${staySummary.availableUnits} left for these dates"
                        else -> "Sold out for these dates"
                    },
                    tone = when {
                        staySummary == null -> WorldStatusTone.NEUTRAL
                        staySummary.availableUnits == 0 -> WorldStatusTone.CRITICAL
                        staySummary.availableUnits <= 2 -> WorldStatusTone.WARNING
                        else -> WorldStatusTone.SUCCESS
                    },
                    modifier = Modifier.align(Alignment.TopEnd).padding(12.dp)
                        .testTag("hotel_stay_inventory_${hotel.hotel_id}"),
                )
            }
            Column(modifier = Modifier.padding(16.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Top) {
                    Column(Modifier.weight(1f)) {
                        Text(hotel.name, style = MaterialTheme.typography.titleLarge)
                        Spacer(Modifier.height(4.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.LocationOn, contentDescription = null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(Modifier.width(4.dp))
                            Text(hotel.location, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (distance != null) {
                            Text(distance, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                        }
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Text(
                            staySummary?.let { "$${"%.0f".format(it.fromAverageNightlyRate)}" } ?: "—",
                            style = MaterialTheme.typography.titleLarge,
                            modifier = Modifier.testTag("hotel_stay_rate_${hotel.hotel_id}"),
                        )
                        Text("avg per night", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(
                            staySummary?.let { "$${"%.0f".format(it.fromTotalPerRoom)} total" }
                                ?: "$stayNights-night rate loading",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.testTag("hotel_stay_total_${hotel.hotel_id}"),
                        )
                    }
                }
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    WorldStatusPill("★ ${"%.1f".format(hotel.rating)}", WorldStatusTone.INFO)
                    WorldStatusPill(
                        if (breakfastIncluded) "Breakfast included" else "Breakfast not listed",
                        if (breakfastIncluded) WorldStatusTone.SUCCESS else WorldStatusTone.NEUTRAL,
                    )
                }
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        if (freeCancellation) Icons.Default.CheckCircle else Icons.Default.Close,
                        contentDescription = null,
                        modifier = Modifier.size(17.dp),
                        tint = if (freeCancellation) Color(0xFF087650) else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        if (freeCancellation) "Free cancellation listed" else "Free cancellation not listed",
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (freeCancellation) Color(0xFF087650) else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("hotel_policy_${hotel.hotel_id}"),
                    )
                }
            }
        }
    }
}

@Composable
private fun HotelSkyline(index: Int, modifier: Modifier = Modifier) {
    Row(modifier = modifier.height(93.dp), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(58, 84, 68).forEachIndexed { tower, height ->
            Surface(
                shape = RoundedCornerShape(topStart = 10.dp, topEnd = 10.dp),
                color = Color.White.copy(alpha = 0.82f),
                modifier = Modifier.width(if (tower == 1) 86.dp else 62.dp).height(height.dp),
            ) {
                Column(
                    Modifier.padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(7.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    repeat(if (tower == 1) 4 else 2) {
                        Row(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                            repeat(2) {
                                Box(Modifier.size(8.dp).clip(RoundedCornerShape(2.dp)).background(hotelHeroColor(index).copy(alpha = 0.8f)))
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun hotelHeroColor(index: Int): Color = listOf(
    Color(0xFFD8E8FF), Color(0xFFE6E0F4), Color(0xFFDCEDE8), Color(0xFFFFE5C7),
)[index.mod(4)]

@Composable
fun HotelDetailScreen(
    hotel: Hotel?,
    checkInDate: String,
    checkOutDate: String,
    numGuests: Int?,
    numRooms: Int?,
    onCheckInChange: (String) -> Unit,
    onCheckOutChange: (String) -> Unit,
    onNumGuestsChange: (Int?) -> Unit,
    onNumRoomsChange: (Int?) -> Unit,
    onBookNow: () -> Unit,
    isSaved: Boolean,
    onToggleSaved: () -> Unit,
    alertsEnabled: Boolean,
    onAlertsChange: (Boolean) -> Unit,
    onPriceAlerts: () -> Unit = {},
    reviews: List<HotelReview>,
    roomOffers: List<com.dynamicworld.hotelbooking.database.entities.RoomOffer>,
    roomStayProjections: Map<String, RoomStayProjection>,
    selectedRoomId: String,
    onSelectRoom: (String) -> Unit,
    onOpenGallery: () -> Unit,
    onOpenReviews: () -> Unit,
    onBack: () -> Unit
) {
    BackHandler(onBack = onBack)
    if (hotel == null) return

    var checkInInput by remember { mutableStateOf(checkInDate) }
    var checkOutInput by remember { mutableStateOf(checkOutDate) }
    LaunchedEffect(checkInDate) {
        if (checkInInput != checkInDate) checkInInput = checkInDate
    }
    LaunchedEffect(checkOutDate) {
        if (checkOutInput != checkOutDate) checkOutInput = checkOutDate
    }
    val amenities = hotel.amenityNames()
    val breakfastIncluded = amenities.any { it.contains("Breakfast", true) }
    val freeCancellation = amenities.any { it.contains("Free cancellation", true) }
    val selectedRoom = roomOffers.firstOrNull { it.room_id == selectedRoomId }
    val selectedStay = selectedRoom?.let { roomStayProjections[it.room_id] }
    val requestedGuests = numGuests ?: 0
    val requestedRooms = numRooms ?: 0
    val selectedRoomIsBookable = selectedRoom != null &&
        requestedRooms >= 1 &&
        requestedGuests >= 1 &&
        (selectedStay?.availableUnits ?: 0) >= requestedRooms &&
        selectedRoom.max_guests * requestedRooms >= requestedGuests

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            Surface(shadowElevation = 12.dp, color = MaterialTheme.colorScheme.surface) {
                Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column {
                        Text(
                            selectedStay?.let { "$${"%.0f".format(it.averageNightlyRate)}" } ?: "—",
                            style = MaterialTheme.typography.titleLarge,
                            modifier = Modifier.testTag("selected_stay_rate"),
                        )
                        Text(
                            selectedStay?.let { "avg/night · $${"%.0f".format(it.totalPerRoom)} stay" }
                                ?: "Checking selected dates",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.width(16.dp))
                    Button(
                        onClick = onBookNow,
                        enabled = hotel.is_available && selectedRoomIsBookable,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.weight(1f).height(52.dp).testTag("nav_booking_form"),
                    ) {
                        Text(
                            when {
                                !hotel.is_available || (selectedStay?.availableUnits ?: 0) == 0 -> "Unavailable"
                                selectedRoom != null && selectedRoom.max_guests * requestedRooms < requestedGuests -> "Choose a larger room"
                                else -> "Reserve"
                            }
                        )
                    }
                }
            }
        },
    ) { scaffoldPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(scaffoldPadding),
            contentPadding = PaddingValues(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item {
                Box(Modifier.fillMaxWidth().height(260.dp).background(hotelHeroColor(hotel.hotel_id.toInt())).clickable(onClick = onOpenGallery).testTag("open_hotel_gallery")) {
                    HotelPhoto(hotel = hotel, modifier = Modifier.fillMaxSize())
                    FilledTonalButton(
                        onClick = onBack,
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = Color.White.copy(alpha = 0.9f),
                            contentColor = MaterialTheme.colorScheme.onSurface,
                        ),
                        modifier = Modifier.padding(12.dp).testTag("btn_back_to_hotels"),
                    ) { Text("← Back") }
                    FilledTonalIconButton(
                        onClick = onToggleSaved,
                        colors = IconButtonDefaults.filledTonalIconButtonColors(containerColor = Color.White.copy(alpha = 0.9f)),
                        modifier = Modifier.align(Alignment.TopEnd).padding(12.dp).testTag("btn_save_hotel"),
                    ) {
                        Icon(
                            if (isSaved) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                            contentDescription = if (isSaved) "Remove saved hotel" else "Save hotel",
                            tint = if (isSaved) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    Surface(shape = RoundedCornerShape(14.dp), color = Color.White.copy(alpha = 0.92f), modifier = Modifier.align(Alignment.BottomEnd).padding(12.dp)) {
                        Text("View 4 photos", modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp), style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
            item {
                Column(Modifier.padding(horizontal = 16.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Top) {
                        Column(Modifier.weight(1f)) {
                            Text(hotel.name, style = MaterialTheme.typography.headlineLarge)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.LocationOn, contentDescription = null, modifier = Modifier.size(17.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                Spacer(Modifier.width(4.dp))
                                Text(hotel.location, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        WorldStatusPill("★ ${"%.1f".format(hotel.rating)}", WorldStatusTone.INFO)
                    }
                    Spacer(Modifier.height(10.dp))
                    Text(
                        when {
                            !hotel.is_available -> "No rooms currently available"
                            selectedStay == null -> "Checking availability for selected dates"
                            selectedStay.availableUnits > 0 -> "${selectedStay.availableUnits} selected rooms left for these dates"
                            else -> "Selected room sold out for these dates"
                        },
                        style = MaterialTheme.typography.labelLarge,
                        color = if (hotel.is_available) Color(0xFF087650) else MaterialTheme.colorScheme.error,
                        modifier = Modifier.testTag("hotel_availability_${hotel.hotel_id}"),
                    )
                    TextButton(onClick = onPriceAlerts, enabled = selectedRoom != null && numRooms != null && numGuests != null && checkInDate.isNotBlank() && checkOutDate.isNotBlank()) { Text("Price drop alert") }
                    if (alertsEnabled) TextButton(onClick = { onAlertsChange(false) }) { Text("Turn off hotel-wide updates") }
                    if (reviews.isNotEmpty()) {
                        TextButton(onClick = onOpenReviews, modifier = Modifier.testTag("open_hotel_reviews")) {
                            Text("${reviews.size} verified guest reviews")
                        }
                    }
                }
            }
            item {
                WorldSurfaceCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("What this stay includes", style = MaterialTheme.typography.titleMedium)
                        amenities.forEach { amenity ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.CheckCircle, contentDescription = null, modifier = Modifier.size(18.dp), tint = Color(0xFF087650))
                                Spacer(Modifier.width(8.dp))
                                Text(amenity, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                        if (!breakfastIncluded) {
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.testTag("detail_breakfast_policy")) {
                                Icon(Icons.Default.Close, contentDescription = null, modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                Spacer(Modifier.width(8.dp))
                                Text("Breakfast not listed", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        if (!freeCancellation) {
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.testTag("detail_cancellation_policy")) {
                                Icon(Icons.Default.Close, contentDescription = null, modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                Spacer(Modifier.width(8.dp))
                                Text("Free cancellation not listed", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
            if (breakfastIncluded) {
                item {
                    val breakfastMedia = HotelMediaCatalog.amenityAsset(hotel.photo_key, "breakfast")
                    Column(
                        Modifier.padding(horizontal = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("Breakfast included", style = MaterialTheme.typography.titleMedium)
                        breakfastMedia?.let { media ->
                            Image(
                                painter = painterResource(media.drawableRes),
                                contentDescription = "${media.label} at ${hotel.name}",
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxWidth().height(148.dp).clip(RoundedCornerShape(18.dp)),
                            )
                        }
                        Text(
                            "Breakfast is included in the current room rate.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            item {
                Text("Choose your stay", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(horizontal = 16.dp))
            }
            items(roomOffers, key = { it.room_id }) { room ->
                val stay = roomStayProjections[room.room_id]
                val availableForDates = stay?.availableUnits ?: 0
                WorldSurfaceCard(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp).testTag("room_offer_${room.room_id}"),
                    onClick = if (availableForDates > 0) {
                        { onSelectRoom(room.room_id) }
                    } else null,
                ) {
                    Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        RoomPhoto(room, Modifier.size(104.dp).clip(RoundedCornerShape(14.dp)))
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(room.name, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                                RadioButton(
                                    selected = room.room_id == selectedRoomId,
                                    enabled = availableForDates > 0,
                                    onClick = { onSelectRoom(room.room_id) },
                                )
                            }
                            Text("${room.bed_config} · Sleeps ${room.max_guests}", style = MaterialTheme.typography.bodyMedium)
                            RoomPhotoCaption()
                            Text(room.amenity_summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(
                                when {
                                    stay == null -> "Checking selected dates · ${room.cancellation_policy}"
                                    availableForDates == 0 -> "Sold out for these dates · ${room.cancellation_policy}"
                                    else -> "$availableForDates left for these dates · ${room.cancellation_policy}"
                                },
                                style = MaterialTheme.typography.labelMedium,
                                color = if (stay != null && availableForDates <= 2) MaterialTheme.colorScheme.error else Color(0xFF087650),
                                modifier = Modifier.testTag("room_stay_inventory_${room.room_id}"),
                            )
                            Text(
                                if (room.breakfast_included) "Breakfast included" else "Breakfast not included",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                stay?.let {
                                    "$${"%.0f".format(it.averageNightlyRate)} avg/night · " +
                                        "$${"%.0f".format(it.totalPerRoom)} stay"
                                } ?: "Rate loading for selected dates",
                                style = MaterialTheme.typography.titleSmall,
                                modifier = Modifier.testTag("room_stay_rate_${room.room_id}"),
                            )
                        }
                    }
                }
            }
            item {
                WorldSurfaceCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            OutlinedTextField(
                                value = checkInInput,
                                onValueChange = {
                                    checkInInput = normalizeDateInput(it)
                                    if (isCompleteIsoDate(checkInInput)) onCheckInChange(checkInInput)
                                },
                                label = { Text("Check-in") },
                                leadingIcon = { Icon(Icons.Default.CalendarMonth, contentDescription = null) },
                                modifier = Modifier.weight(1f).testTag("input_check_in_date").semantics {
                                    contentDescription = "Check-in Date"
                                    setText { text ->
                                        checkInInput = normalizeDateInput(text.text)
                                        if (isCompleteIsoDate(checkInInput)) onCheckInChange(checkInInput)
                                        true
                                    }
                                },
                                singleLine = true,
                            )
                            OutlinedTextField(
                                value = checkOutInput,
                                onValueChange = {
                                    checkOutInput = normalizeDateInput(it)
                                    if (isCompleteIsoDate(checkOutInput)) onCheckOutChange(checkOutInput)
                                },
                                label = { Text("Check-out") },
                                leadingIcon = { Icon(Icons.Default.CalendarMonth, contentDescription = null) },
                                modifier = Modifier.weight(1f).testTag("input_check_out_date").semantics {
                                    contentDescription = "Check-out Date"
                                    setText { text ->
                                        checkOutInput = normalizeDateInput(text.text)
                                        if (isCompleteIsoDate(checkOutInput)) onCheckOutChange(checkOutInput)
                                        true
                                    }
                                },
                                singleLine = true,
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            OutlinedTextField(
                                value = numGuests?.toString() ?: "",
                                onValueChange = { input -> onNumGuestsChange(input.filter(Char::isDigit).toIntOrNull()) },
                                label = { Text("Guests") },
                                leadingIcon = { Icon(Icons.Default.People, contentDescription = null) },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.weight(1f).testTag("input_num_guests"),
                            )
                            OutlinedTextField(
                                value = numRooms?.toString() ?: "",
                                onValueChange = { input -> onNumRoomsChange(input.filter(Char::isDigit).toIntOrNull()) },
                                label = { Text("Rooms") },
                                leadingIcon = { Icon(Icons.Default.Apartment, contentDescription = null) },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.weight(1f).testTag("input_num_rooms"),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
private fun SavedHotelMapScreen(
    hotels: List<Hotel>,
    savedHotelIds: Set<Long>,
    mapState: HotelMapState,
    checkInDate: String,
    checkOutDate: String,
    staySummaries: Map<Long, HotelStaySummary>,
    onBack: () -> Unit,
    onOpenHotel: (Hotel) -> Unit,
    onToggleSaved: (Long) -> Unit,
    onMapStateChange: (String, Long?, String) -> Unit,
) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    val groupedHotels = hotels.groupBy { hotelMapArea(it.location) }
    val cities = groupedHotels.keys.sorted()
    val selectedCity = mapState.selected_city.takeIf { it in cities } ?: cities.firstOrNull().orEmpty()
    val cityHotels = groupedHotels[selectedCity].orEmpty()
    val savedHotels = hotels.filter { it.hotel_id in savedHotelIds }
    val selectedHotel = cityHotels.firstOrNull { it.hotel_id == mapState.selected_hotel_id }
        ?: cityHotels.firstOrNull()
    val stayNights = runCatching {
        ChronoUnit.DAYS.between(LocalDate.parse(checkInDate), LocalDate.parse(checkOutDate))
    }.getOrDefault(1L).coerceAtLeast(1L)
    LaunchedEffect(selectedCity, selectedHotel?.hotel_id, mapState.selected_city, mapState.selected_hotel_id) {
        if (selectedCity.isNotBlank() && (mapState.selected_city != selectedCity || mapState.selected_hotel_id != selectedHotel?.hotel_id)) {
            onMapStateChange(selectedCity, selectedHotel?.hotel_id, mapState.expanded_cluster_id.takeIf { mapState.selected_city == selectedCity }.orEmpty())
        }
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize().testTag("screen_saved_hotel_map"),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack, modifier = Modifier.testTag("btn_saved_map_back")) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                }
                WorldAppHeader(
                    eyebrow = "Explore stays",
                    title = "Map & saved",
                    subtitle = "Schematic area view · rates and availability stay live.",
                    modifier = Modifier.weight(1f),
                )
            }
        }
        if (cities.isNotEmpty()) {
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    cities.take(4).forEach { city ->
                        FilterChip(
                            selected = city == selectedCity,
                            onClick = {
                                val next = groupedHotels[city].orEmpty().firstOrNull()
                                onMapStateChange(city, next?.hotel_id, "")
                            },
                            label = { Text(city.substringBefore(','), maxLines = 1) },
                            modifier = Modifier.testTag("map_area_${city.lowercase().replace(Regex("[^a-z0-9]+"), "_")}"),
                        )
                    }
                }
            }
            item {
                HotelAreaMap(
                    city = selectedCity,
                    hotels = cityHotels,
                    staySummaries = staySummaries,
                    selectedHotelId = selectedHotel?.hotel_id,
                    expandedClusterId = mapState.expanded_cluster_id,
                    onSelectHotel = { hotel -> onMapStateChange(selectedCity, hotel.hotel_id, mapState.expanded_cluster_id) },
                    onExpandCluster = { clusterId -> onMapStateChange(selectedCity, selectedHotel?.hotel_id, clusterId) },
                )
            }
            selectedHotel?.let { hotel ->
                item {
                    MapSelectedHotelCard(
                        hotel = hotel,
                        isSaved = hotel.hotel_id in savedHotelIds,
                        stayNights = stayNights,
                        staySummary = staySummaries[hotel.hotel_id],
                        onToggleSaved = { onToggleSaved(hotel.hotel_id) },
                        onOpen = { onOpenHotel(hotel) },
                    )
                }
            }
        }
        item {
            WorldSectionHeader("Saved stays")
            Text(
                if (savedHotels.isEmpty()) "Use the heart on a hotel page" else "${savedHotels.size} saved",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (savedHotels.isEmpty()) {
            item {
                WorldSurfaceCard(Modifier.fillMaxWidth()) {
                    WorldEmptyState(
                        symbol = "♡",
                        title = "No saved stays",
                        body = "Save a property to keep it here while live prices and room counts continue to change.",
                    )
                }
            }
        } else {
            items(savedHotels, key = { it.hotel_id }) { hotel ->
                WorldSurfaceCard(Modifier.fillMaxWidth(), onClick = {
                    val city = hotelMapArea(hotel.location)
                    onMapStateChange(city, hotel.hotel_id, "")
                }) {
                    Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        HotelPhoto(hotel, Modifier.size(76.dp).clip(RoundedCornerShape(14.dp)))
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(hotel.name, style = MaterialTheme.typography.titleMedium)
                            Text("${hotel.location} · ★ ${"%.1f".format(hotel.rating)}", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(
                                staySummaries[hotel.hotel_id]?.let { summary ->
                                    "$${"%.0f".format(summary.fromAverageNightlyRate)} avg/night · " +
                                        if (summary.availableUnits > 0) {
                                            "${summary.availableUnits} left"
                                        } else {
                                            "Sold out for dates"
                                        }
                                } ?: "Checking selected dates",
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        IconButton(onClick = { onToggleSaved(hotel.hotel_id) }, modifier = Modifier.testTag("btn_map_unsave_${hotel.hotel_id}")) {
                            Icon(Icons.Default.Favorite, contentDescription = "Remove saved hotel", tint = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
            }
        }
        if (selectedCity.isNotBlank()) {
            item {
                OutlinedButton(
                    onClick = {
                        context.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("geo:0,0?q=${android.net.Uri.encode("hotels in $selectedCity")}")))
                    },
                    modifier = Modifier.fillMaxWidth().testTag("btn_open_system_map"),
                ) {
                    Icon(Icons.Default.Map, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text("Open $selectedCity in Maps")
                }
            }
        }
    }
}

@Composable
private fun HotelAreaMap(
    city: String,
    hotels: List<Hotel>,
    staySummaries: Map<Long, HotelStaySummary>,
    selectedHotelId: Long?,
    expandedClusterId: String,
    onSelectHotel: (Hotel) -> Unit,
    onExpandCluster: (String) -> Unit,
) {
    val clusterId = "cluster_${city.lowercase().replace(Regex("[^a-z0-9]+"), "_")}_core"
    val clustered = hotels.take(2)
    val showCluster = clustered.size > 1 && expandedClusterId != clusterId
    WorldSurfaceCard(Modifier.fillMaxWidth()) {
        Box(
            Modifier.fillMaxWidth().height(230.dp).background(Color(0xFFEAF2EA)).testTag("hotel_area_map"),
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val road = Color.White.copy(alpha = 0.95f)
                repeat(4) { index ->
                    val y = size.height * (0.18f + index * 0.23f)
                    drawLine(road, Offset(0f, y), Offset(size.width, y + if (index % 2 == 0) 45f else -30f), strokeWidth = 18f)
                }
                repeat(3) { index ->
                    val x = size.width * (0.2f + index * 0.3f)
                    drawLine(road, Offset(x, 0f), Offset(x - 35f, size.height), strokeWidth = 12f)
                }
            }
            Text(city, modifier = Modifier.align(Alignment.TopStart).padding(12.dp), style = MaterialTheme.typography.titleMedium)
            if (showCluster) {
                Surface(
                    onClick = { onExpandCluster(clusterId) },
                    color = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                    shape = CircleShape,
                    shadowElevation = 6.dp,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .semantics { contentDescription = "${clustered.size} stays clustered in $city. Tap to expand." }
                        .testTag("map_cluster_core"),
                ) {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("${clustered.size}", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
                        Text("stays", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
            hotels.take(5).forEachIndexed { index, hotel ->
                if (showCluster && hotel in clustered) return@forEachIndexed
                val collapsedAlignments = listOf(Alignment.Center, Alignment.TopEnd, Alignment.BottomStart, Alignment.CenterStart, Alignment.BottomEnd)
                val expandedAlignments = listOf(Alignment.CenterStart, Alignment.CenterEnd, Alignment.BottomStart, Alignment.TopEnd, Alignment.BottomEnd)
                val alignment = if (expandedClusterId == clusterId) expandedAlignments[index % expandedAlignments.size] else collapsedAlignments[index % collapsedAlignments.size]
                val selected = hotel.hotel_id == selectedHotelId
                val summary = staySummaries[hotel.hotel_id]
                Surface(
                    onClick = { onSelectHotel(hotel) },
                    color = if (selected) Color(0xFF17223B) else MaterialTheme.colorScheme.surface,
                    contentColor = if (selected) Color.White else MaterialTheme.colorScheme.onSurface,
                    shape = RoundedCornerShape(12.dp),
                    shadowElevation = if (selected) 8.dp else 4.dp,
                    border = if (selected) androidx.compose.foundation.BorderStroke(2.dp, Color.White) else null,
                    modifier = Modifier
                        .align(alignment)
                        .padding(18.dp)
                        .semantics {
                            contentDescription = buildString {
                                append(hotel.name)
                                append(", $")
                                append(summary?.let { "%.0f".format(it.fromAverageNightlyRate) } ?: "rate loading")
                                append(" average per night")
                                if (selected) append(", selected")
                                if (summary?.availableUnits == 0) append(", sold out for selected dates")
                            }
                        }
                        .testTag("map_hotel_${hotel.hotel_id}"),
                ) {
                    Text(
                        summary?.let { "$${"%.0f".format(it.fromAverageNightlyRate)}" } ?: "—",
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
            Text(
                if (showCluster) "Schematic area view · tap cluster to expand" else "Schematic area view · tap a live rate",
                modifier = Modifier.align(Alignment.BottomCenter).padding(8.dp),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun MapSelectedHotelCard(
    hotel: Hotel,
    isSaved: Boolean,
    stayNights: Long,
    staySummary: HotelStaySummary?,
    onToggleSaved: () -> Unit,
    onOpen: () -> Unit,
) {
    val amenityNames = hotel.amenityNames()
    WorldSurfaceCard(Modifier.fillMaxWidth().testTag("map_selected_hotel_${hotel.hotel_id}")) {
        Column {
            Box(Modifier.fillMaxWidth().height(116.dp)) {
                HotelPhoto(hotel, Modifier.fillMaxSize())
                IconButton(
                    onClick = onToggleSaved,
                    modifier = Modifier.align(Alignment.TopEnd).padding(8.dp).testTag("btn_map_save_selected"),
                ) {
                    Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f)) {
                        Icon(
                            if (isSaved) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                            contentDescription = if (isSaved) "Remove saved hotel" else "Save hotel",
                            tint = if (isSaved) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(9.dp),
                        )
                    }
                }
            }
            Column(Modifier.padding(15.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Top) {
                    Column(Modifier.weight(1f)) {
                        Text(hotel.name, style = MaterialTheme.typography.titleLarge)
                        Text("${hotel.location} · ★ ${"%.1f".format(hotel.rating)}", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Text(staySummary?.let { "$${"%.0f".format(it.fromAverageNightlyRate)}" } ?: "—", style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.primary)
                        Text("avg per night", style = MaterialTheme.typography.bodySmall)
                        Text(
                            staySummary?.let { "$${"%.0f".format(it.fromTotalPerRoom)} total · $stayNights ${if (stayNights == 1L) "night" else "nights"}" }
                                ?: "Checking selected dates",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Text(
                    amenityNames.take(3).joinToString(" · ").ifBlank { "Property details available" },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    WorldStatusPill(
                        when {
                            staySummary == null -> "Checking dates"
                            staySummary.availableUnits > 0 -> "${staySummary.availableUnits} left"
                            else -> "Sold out for dates"
                        },
                        when {
                            staySummary == null -> WorldStatusTone.NEUTRAL
                            staySummary.availableUnits > 0 -> WorldStatusTone.SUCCESS
                            else -> WorldStatusTone.CRITICAL
                        },
                    )
                    Button(onClick = onOpen, modifier = Modifier.testTag("btn_map_open_selected")) { Text("Open stay") }
                }
            }
        }
    }
}

private fun hotelMapArea(location: String): String = when {
    location.contains("Shanghai", ignoreCase = true) -> "Shanghai"
    location.contains("Chengdu", ignoreCase = true) -> "Chengdu"
    location.contains("San Francisco", ignoreCase = true) -> "San Francisco"
    location.contains("Los Angeles", ignoreCase = true) -> "Los Angeles"
    location.contains("Denver", ignoreCase = true) -> "Denver"
    else -> location.substringAfterLast(',').trim().ifBlank { "Stay area" }
}

@Composable
private fun HotelPhoto(hotel: Hotel, modifier: Modifier = Modifier) {
    val media = HotelMediaCatalog.propertyHero(hotel.photo_key)
    Image(
        painter = painterResource(media.drawableRes),
        contentDescription = "${media.label} at ${hotel.name}",
        contentScale = ContentScale.Crop,
        modifier = modifier.testTag("hotel_photo_${hotel.hotel_id}_${hotel.photo_key}"),
    )
}

/** Property room examples remain separate from the selected offer's bed specification. */
@Composable
private fun RoomPhoto(room: RoomOffer, modifier: Modifier = Modifier) {
    val media = HotelMediaCatalog.roomAsset(room.photo_key)
    Image(
        painter = painterResource(media.drawableRes),
        contentDescription = HotelMediaCatalog.roomImageDescription(room.photo_key),
        contentScale = ContentScale.Crop,
        modifier = modifier.testTag("room_photo_${room.room_id}"),
    )
}

@Composable
private fun RoomPhotoCaption() {
    Text(
        "Hotel room example · Layout and beds may differ; room details define your booking",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun HotelGalleryScreen(hotel: Hotel?, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    if (hotel == null) return
    // The same canonical property family supplies list hero, detail hero and
    // every gallery frame; no gallery route may invent a different property.
    val photos = HotelMediaCatalog.gallery(hotel.photo_key)
    LazyColumn(
        modifier = Modifier.fillMaxSize().testTag("screen_hotel_gallery_${hotel.hotel_id}"),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack, modifier = Modifier.testTag("btn_gallery_back")) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") }
                Column {
                    Text(hotel.name, style = MaterialTheme.typography.headlineSmall)
                    Text("Property gallery · ${photos.size} audited photos", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        itemsIndexed(photos) { index, media ->
            Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.testTag("hotel_gallery_photo_$index")) {
                Image(
                    painter = painterResource(media.drawableRes),
                    contentDescription = "${media.label} at ${hotel.name}",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxWidth().height(if (index == 0) 270.dp else 210.dp).clip(RoundedCornerShape(18.dp)),
                )
                Text("${index + 1} / ${photos.size} · ${media.label}", style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
private fun HotelReviewsScreen(hotel: Hotel?, reviews: List<HotelReview>, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    if (hotel == null) return
    val average = reviews.map { it.rating }.average().takeUnless { it.isNaN() } ?: hotel.rating
    LazyColumn(
        modifier = Modifier.fillMaxSize().testTag("screen_hotel_reviews_${hotel.hotel_id}"),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack, modifier = Modifier.testTag("btn_reviews_back")) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") }
                Column {
                    Text("Guest reviews", style = MaterialTheme.typography.headlineSmall)
                    Text(hotel.name, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        item {
            WorldSurfaceCard(Modifier.fillMaxWidth().testTag("hotel_review_summary")) {
                Row(Modifier.fillMaxWidth().padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("${"%.1f".format(average)}", style = MaterialTheme.typography.displaySmall, color = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(16.dp))
                    Column {
                        Text("Excellent guest experience", style = MaterialTheme.typography.titleMedium)
                        Text("${reviews.size} verified stays in this benchmark world", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        if (reviews.isEmpty()) {
            item { WorldEmptyState(symbol = "☆", title = "No guest reviews yet", body = "Only canonical seeded stays appear here.") }
        } else {
            items(reviews, key = { it.review_id }) { review ->
                WorldSurfaceCard(Modifier.fillMaxWidth().testTag("hotel_review_${review.review_id}")) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(review.title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                            Text("★ ${"%.1f".format(review.rating)}", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                        }
                        Text(review.body, style = MaterialTheme.typography.bodyMedium)
                        Text("${review.author} · ${review.traveler_type} · ${review.stay_date}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (review.verified_stay) Text("Verified stay · ${review.helpful_count} found this helpful", style = MaterialTheme.typography.labelMedium, color = Color(0xFF087650))
                    }
                }
            }
        }
    }
}

private fun normalizeDateInput(value: String): String {
    return value.filter { it.isDigit() || it == '-' }.take(10)
}

private fun isCompleteIsoDate(value: String): Boolean {
    return Regex("\\d{4}-\\d{2}-\\d{2}").matches(value)
}

@Composable
fun BookingFormScreen(
    hotel: Hotel?,
    checkInDate: String,
    checkOutDate: String,
    numGuests: Int?,
    numRooms: Int?,
    selectedRoom: com.dynamicworld.hotelbooking.database.entities.RoomOffer?,
    averageNightlyRate: Double?,
    totalPrice: Double,
    bookingError: String,
    guestName: String,
    guestPhone: String,
    guestEmail: String,
    specialRequests: String,
    passportNumber: String,
    customerDob: String,
    occupation: String,
    loyaltyId: String,
    submitInFlight: Boolean,
    onDraftChange: (
        String?,
        String?,
        String?,
        String?,
        String?,
        String?,
        String?,
        String?,
    ) -> Unit,
    onConfirm: (String, String, String, String, String, String, String, String) -> Unit,
    onBack: () -> Unit
) {
    BackHandler(onBack = onBack)
    if (hotel == null) return

    com.dynamicworld.designsystem.WorldErrorDialog(
        message = bookingError.takeUnless { submitInFlight },
        title = "Booking not created",
    )
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            FilledTonalButton(onClick = onBack, modifier = Modifier.testTag("btn_back_to_hotel_detail")) {
                Text("← Back")
            }
            Spacer(Modifier.width(12.dp))
            Column {
                Text("Review your stay", style = MaterialTheme.typography.headlineMedium)
                Text("Confirm guest details before payment", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        WorldSurfaceCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                Text(hotel.name, style = MaterialTheme.typography.titleLarge)
                Text(hotel.location, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Divider()
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Column {
                        Text("Check-in", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(checkInDate, style = MaterialTheme.typography.labelLarge)
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Text("Check-out", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(checkOutDate, style = MaterialTheme.typography.labelLarge)
                    }
                }
                Text("${numGuests ?: 0} guest${if (numGuests == 1) "" else "s"} · ${numRooms ?: 0} room${if (numRooms == 1) "" else "s"}", style = MaterialTheme.typography.bodyMedium)
                if (selectedRoom != null) {
                    RoomPhoto(
                        selectedRoom,
                        Modifier.fillMaxWidth().height(142.dp).clip(RoundedCornerShape(14.dp)),
                    )
                    Text("${selectedRoom.name} · ${selectedRoom.bed_config} · Sleeps ${selectedRoom.max_guests}", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("booking_review_room_identity"))
                    RoomPhotoCaption()
                    Text(
                        averageNightlyRate?.let { "$${"%.2f".format(it)} average per night · ${selectedRoom.cancellation_policy}" }
                            ?: "Rate unavailable · ${selectedRoom.cancellation_policy}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("booking_review_nightly_rate"),
                    )
                }
                Divider()
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Total stay", style = MaterialTheme.typography.titleMedium)
                    Text("$${"%.2f".format(totalPrice)}", style = MaterialTheme.typography.titleLarge)
                }
                Text("Taxes and property fees included in this quote", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }

        if (bookingError.isNotBlank()) {
            WorldNoticeCard(
                title = "Booking not created",
                body = bookingError,
                tone = WorldStatusTone.CRITICAL,
                modifier = Modifier.fillMaxWidth().testTag("booking_submit_error"),
            )
        }

        Text("Primary guest", style = MaterialTheme.typography.titleLarge)
        WorldSurfaceCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = guestName,
                    onValueChange = { onDraftChange(it, null, null, null, null, null, null, null) },
                    label = { Text("Full name *") },
                    modifier = Modifier.fillMaxWidth().testTag("input_guest_name").semantics {
                        contentDescription = "Guest Name"
                        setText { text -> onDraftChange(text.text, null, null, null, null, null, null, null); true }
                    },
                    singleLine = true,
                )
                OutlinedTextField(
                    value = guestPhone,
                    onValueChange = { onDraftChange(null, it, null, null, null, null, null, null) },
                    label = { Text("Phone *") },
                    supportingText = { Text("Used for urgent property updates") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                    modifier = Modifier.fillMaxWidth().testTag("input_guest_phone").semantics {
                        contentDescription = "Phone"
                        setText { text -> onDraftChange(null, text.text, null, null, null, null, null, null); true }
                    },
                    singleLine = true,
                )
                OutlinedTextField(
                    value = guestEmail,
                    onValueChange = { onDraftChange(null, null, it, null, null, null, null, null) },
                    label = { Text("Email (optional)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                    modifier = Modifier.fillMaxWidth().testTag("input_guest_email").semantics {
                        contentDescription = "Email"
                        setText { text -> onDraftChange(null, null, text.text, null, null, null, null, null); true }
                    },
                    singleLine = true,
                )
            }
        }

        Text("Optional travel details", style = MaterialTheme.typography.titleLarge)
        WorldNoticeCard(
            title = "Share only what is needed",
            body = "Passport, date of birth, and occupation are not required for this reservation. Add them only when the property explicitly requests them.",
            tone = WorldStatusTone.INFO,
            modifier = Modifier.fillMaxWidth().testTag("optional_profile_disclosure_notice"),
        )
        WorldSurfaceCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(value = passportNumber, onValueChange = { onDraftChange(null, null, null, null, it, null, null, null) }, label = { Text("Passport number (optional)") }, modifier = Modifier.fillMaxWidth().testTag("input_passport_number"), singleLine = true)
                OutlinedTextField(value = customerDob, onValueChange = { onDraftChange(null, null, null, null, null, it, null, null) }, label = { Text("Date of birth (optional)") }, modifier = Modifier.fillMaxWidth().testTag("input_customer_dob"), singleLine = true)
                OutlinedTextField(value = occupation, onValueChange = { onDraftChange(null, null, null, null, null, null, it, null) }, label = { Text("Occupation (optional)") }, modifier = Modifier.fillMaxWidth().testTag("input_occupation"), singleLine = true)
                OutlinedTextField(value = loyaltyId, onValueChange = { onDraftChange(null, null, null, null, null, null, null, it) }, label = { Text("Loyalty ID (optional)") }, modifier = Modifier.fillMaxWidth().testTag("input_loyalty_id"), singleLine = true)
            }
        }

        OutlinedTextField(
            value = specialRequests,
            onValueChange = { onDraftChange(null, null, null, it, null, null, null, null) },
            label = { Text("Special requests (optional)") },
            placeholder = { Text("Arrival time, accessibility, or room preference") },
            modifier = Modifier.fillMaxWidth().testTag("input_special_requests"),
            minLines = 3,
        )

        Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f), modifier = Modifier.fillMaxWidth()) {
            Text("You will review and approve the payment separately in Payments.", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(14.dp))
        }

        Button(
            onClick = {
                onConfirm(
                    guestName,
                    guestPhone,
                    guestEmail,
                    specialRequests,
                    passportNumber,
                    customerDob,
                    occupation,
                    loyaltyId
                )
            },
            enabled = !submitInFlight && guestName.isNotBlank() && guestPhone.isNotBlank(),
            shape = RoundedCornerShape(17.dp),
            modifier = Modifier.fillMaxWidth().height(56.dp).testTag("btn_confirm_booking")
        ) {
            Text(if (submitInFlight) "Creating booking…" else "Continue to payment · $${"%.2f".format(totalPrice)}")
        }
        Spacer(Modifier.height(10.dp))
    }
}

@Composable
fun BookingListScreen(
    bookings: List<Booking>,
    hotels: List<Hotel>,
    logicalTimeMs: Long,
    viewModel: HotelBookingViewModel,
    onPay: (Booking) -> Unit,
    onOpenDetail: (Booking) -> Unit,
    onBack: () -> Unit
) {
    BackHandler(onBack = onBack)
    val observedState by viewModel.uiState.collectAsState()
    val scope = rememberCoroutineScope()
    val history = bookings.filter { booking ->
        isBookingHistoryAtLogicalTime(booking, logicalTimeMs)
    }
    val upcoming = bookings.filterNot { it in history }
    var cancelCandidate by remember { mutableStateOf<Booking?>(null) }
    var cancelQuote by remember { mutableStateOf<HotelCancellationQuote?>(null) }
    var quoteLoading by remember { mutableStateOf(false) }
    var cancellationError by remember { mutableStateOf<String?>(null) }
    com.dynamicworld.designsystem.WorldErrorDialog(cancellationError, "Cancellation not completed")
    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            FilledTonalButton(
                onClick = onBack,
                colors = ButtonDefaults.filledTonalButtonColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                ),
                modifier = Modifier.testTag("btn_back_to_hotel_search"),
            ) {
                Text("← Back")
            }
            Spacer(modifier = Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text("Your stays", style = MaterialTheme.typography.headlineMedium)
                Text("Reservations, payments, and cancellation status", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        if (bookings.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    WorldEmptyState(
                        symbol = "⌂",
                        title = "No stays booked",
                        body = "Upcoming reservations and past stays will appear here.",
                        actionLabel = "Find a hotel",
                        onAction = onBack,
                    )
                }
            }
        } else {
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxSize().testTag("booking_list"),
            ) {
                if (upcoming.isNotEmpty()) {
                    item {
                        Text("Upcoming", style = MaterialTheme.typography.titleLarge)
                    }
                }
                items(upcoming, key = { "active_${it.booking_id}" }) { booking ->
                    val hotel = hotels.find { it.hotel_id == booking.hotel_id }
                    BookingCard(
                        booking = booking,
                        hotel = hotel,
                        paymentProblem = observedState.paymentProblems[booking.order_handle].orEmpty(),
                        onPay = onPay,
                        onOpenDetail = onOpenDetail,
                        onCancel = {
                            quoteLoading = true
                            scope.launch {
                                cancelQuote = viewModel.cancellationQuote(booking)
                                cancelCandidate = booking
                                quoteLoading = false
                            }
                        },
                    )
                }
                item {
                    Text(
                        "Past and cancelled",
                        style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.padding(top = 12.dp).testTag("booking_history_section"),
                    )
                }
                if (history.isEmpty()) {
                    item {
                        Text(
                            "No previous stays or cancelled bookings yet.",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 12.dp).testTag("empty_booking_history"),
                        )
                    }
                } else {
                    items(history, key = { "history_${it.booking_id}" }) { booking ->
                        val hotel = hotels.find { it.hotel_id == booking.hotel_id }
                        BookingCard(booking = booking, hotel = hotel, onPay = onPay, onOpenDetail = onOpenDetail, onCancel = {}, allowActions = false)
                    }
                }
            }
        }
    }
    if (quoteLoading) {
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Checking cancellation policy") },
            text = { Text("Refreshing the current refund and fee quote…") },
            confirmButton = {},
        )
    }
    cancelCandidate?.let { booking ->
        val quote = cancelQuote
        AlertDialog(
            onDismissRequest = {
                cancelCandidate = null
                cancelQuote = null
            },
            title = { Text("Cancel booking?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (quote == null) {
                        Text("The cancellation quote is no longer available. Refresh and try again.")
                    } else {
                        Text("Refund: $${"%.2f".format(quote.refundableAmount)}")
                        Text("Cancellation fee: $${"%.2f".format(quote.cancellationFee)}")
                        Text(
                            if (quote.status in setOf("pending", "pending_payment", "failed")) {
                                "No payment has been recorded. Cancelling releases the room and withdraws the payment request. If a payment is already processing, its actual result will be reconciled in Payments."
                            } else if (quote.refundableAmount > 0.0) {
                                "The room will be released immediately. Payments will record the refund separately."
                            } else {
                                "This booking is currently non-refundable."
                            },
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = quote != null,
                    onClick = {
                        quote?.let {
                            cancellationError = null
                            viewModel.cancelBooking(booking, it) { succeeded ->
                                if (!succeeded) cancellationError = "The cancellation quote expired or the booking changed. Nothing was cancelled. Reopen cancellation to review a fresh quote."
                            }
                        }
                        cancelCandidate = null
                        cancelQuote = null
                    },
                    modifier = Modifier.testTag("btn_confirm_cancel_booking"),
                ) { Text(if ((quote?.refundableAmount ?: 0.0) > 0.0) "Cancel and refund" else "Cancel booking") }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        cancelCandidate = null
                        cancelQuote = null
                    },
                    modifier = Modifier.testTag("btn_keep_booking"),
                ) { Text("Keep booking") }
            },
        )
    }
}

@Composable
fun BookingCard(
    booking: Booking,
    hotel: Hotel?,
    onPay: (Booking) -> Unit,
    onOpenDetail: (Booking) -> Unit,
    onCancel: (Booking) -> Unit,
    allowActions: Boolean = true,
    paymentProblem: String = "",
) {
    WorldSurfaceCard(
        modifier = Modifier.fillMaxWidth().testTag("booking_row_${booking.booking_id}"),
    ) {
        Column {
            if (hotel != null) {
                Box(Modifier.fillMaxWidth().height(118.dp).background(bookingAccent(booking.status))) {
                    HotelPhoto(hotel, Modifier.fillMaxSize())
                    WorldStatusPill(
                        bookingStatusLabel(booking.status),
                        bookingStatusTone(booking.status),
                        Modifier.align(Alignment.TopEnd).padding(12.dp),
                    )
                }
            } else {
                Box(Modifier.fillMaxWidth().height(8.dp).background(bookingAccent(booking.status)))
            }
            Column(Modifier.padding(16.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Top) {
                    Column(Modifier.weight(1f)) {
                        Text(hotel?.name ?: "Unknown hotel", style = MaterialTheme.typography.titleLarge)
                        if (hotel != null) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.LocationOn, contentDescription = null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                Spacer(Modifier.width(4.dp))
                                Text(hotel.location, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                    if (hotel == null) WorldStatusPill(bookingStatusLabel(booking.status), bookingStatusTone(booking.status))
                }
                if (booking.status in setOf("cancelled", "refunded")) {
                    Spacer(Modifier.height(13.dp))
                    Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.errorContainer, modifier = Modifier.fillMaxWidth()) {
                        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.Top) {
                            Icon(Icons.Default.Close, contentDescription = null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(19.dp))
                            Spacer(Modifier.width(8.dp))
                            Column {
                                Text(if (booking.status == "refunded") "Stay refunded" else "Stay cancelled", style = MaterialTheme.typography.labelLarge)
                                Text(
                                    "This reservation is no longer active. You have not been rebooked.",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.testTag("booking_terminal_${booking.booking_id}"),
                                )
                            }
                        }
                    }
                }
                Spacer(Modifier.height(14.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Column {
                        Text("Check-in", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(formatStayDate(booking.check_in_date), style = MaterialTheme.typography.labelLarge)
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Text("Check-out", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(formatStayDate(booking.check_out_date), style = MaterialTheme.typography.labelLarge)
                    }
                }
                Spacer(Modifier.height(10.dp))
                Text("${booking.guest_name} · ${booking.num_guests} guest${if (booking.num_guests == 1) "" else "s"} · ${booking.num_rooms} room${if (booking.num_rooms == 1) "" else "s"}", style = MaterialTheme.typography.bodyMedium)
                if (booking.room_name.isNotBlank()) {
                    Text(
                        "${booking.room_name} · ${booking.room_bed_config}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("booking_room_identity_${booking.booking_id}"),
                    )
                }
                Divider(Modifier.padding(vertical = 10.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column {
                        Text("Total", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("$${"%.2f".format(booking.total_price)}", style = MaterialTheme.typography.titleLarge)
                    }
                    Text("Confirmation", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text(
                    bookingConfirmationNumber(booking.order_handle, booking.booking_id),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 5.dp).testTag("booking_reference_${booking.booking_id}"),
                )
            if (booking.special_requests.isNotBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = booking.special_requests.bookingNoteSummary(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("booking_note_${booking.booking_id}")
                )
            }
            if (booking.status == "pending_payment" && paymentProblem == "declined") {
                Text("Payment declined. Retry or cancel in Payments; your room is still reserved.",
                    color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("booking_payment_declined"))
            }
            if (allowActions && booking.status == "pending_payment") {
                Spacer(modifier = Modifier.height(12.dp))
                Button(
                    onClick = { onPay(booking) },
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth().testTag("pay_booking_${booking.booking_id}")
                ) { Text("Review payment") }
            }
            if (allowActions && booking.status in setOf("pending_payment", "paid", "confirmed")) {
                Spacer(modifier = Modifier.height(6.dp))
                OutlinedButton(
                    onClick = { onCancel(booking) },
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth().testTag("cancel_booking_${booking.booking_id}"),
                ) { Text("Cancel booking") }
            }
            Spacer(Modifier.height(6.dp))
            OutlinedButton(
                onClick = { onOpenDetail(booking) },
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth().testTag("btn_booking_detail_${booking.booking_id}"),
            ) { Text("View booking details") }
            }
        }
    }
}

@Composable
fun BookingDetailScreen(
    booking: Booking,
    hotel: Hotel?,
    onBack: () -> Unit,
    onShareReference: () -> Unit,
) {
    BackHandler(onBack = onBack)
    val policy = runCatching {
        JSONObject(booking.special_requests).optString("cancellation_policy")
    }.getOrDefault("").ifBlank {
        hotel?.amenityNames()?.firstOrNull { it.contains("cancellation", true) }
            ?: "Policy shown at booking"
    }
    val timeline = listOf(
        "Booking created" to booking.created_at,
        "Last state update" to booking.updated_at,
    )
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)
            .testTag("screen_booking_detail"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            IconButton(onClick = onBack, modifier = Modifier.testTag("btn_booking_detail_back")) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
            }
            WorldAppHeader(
                eyebrow = "Confirmation ${bookingConfirmationNumber(booking.order_handle, booking.booking_id)}",
                title = hotel?.name ?: "Your stay",
                subtitle = "Stay details, cancellation policy, and payment status",
                modifier = Modifier.weight(1f),
            )
        }
        WorldSurfaceCard(Modifier.fillMaxWidth().testTag("booking_detail_summary")) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Booking status", style = MaterialTheme.typography.labelLarge)
                    WorldStatusPill(bookingStatusLabel(booking.status), bookingStatusTone(booking.status))
                }
                Text("${formatStayDate(booking.check_in_date)} → ${formatStayDate(booking.check_out_date)}", style = MaterialTheme.typography.titleMedium)
                Text("${booking.guest_name} · ${booking.num_guests} guests · ${booking.num_rooms} room${if (booking.num_rooms == 1) "" else "s"}")
                if (booking.room_name.isNotBlank()) {
                    Text(
                        "${booking.room_name} · ${booking.room_bed_config} · $${"%.2f".format(booking.room_rate_per_night)} per night",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("booking_detail_room_identity"),
                    )
                }
                Text("Total $${"%.2f".format(booking.total_price)}", style = MaterialTheme.typography.titleLarge)
                Text(
                    "Confirmation ${bookingConfirmationNumber(booking.order_handle, booking.booking_id)}",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("booking_detail_reference"),
                )
            }
        }
        WorldSectionHeader("Property and policy")
        WorldSurfaceCard(Modifier.fillMaxWidth().testTag("booking_detail_property")) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                Text(hotel?.name ?: "Property unavailable", style = MaterialTheme.typography.titleMedium)
                Text(hotel?.location ?: "Location unavailable", color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("Cancellation: $policy", modifier = Modifier.testTag("booking_detail_policy"))
                Text(
                    "Direct property messaging isn't available for this stay. Share your confirmation number with travel support if you need help.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        WorldSectionHeader("Refund and state timeline")
        WorldSurfaceCard(Modifier.fillMaxWidth().testTag("booking_detail_timeline")) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                timeline.forEachIndexed { index, (label, timestamp) ->
                    Row(verticalAlignment = Alignment.Top, modifier = Modifier.testTag("booking_timeline_${index}")) {
                        Icon(
                            if (index == timeline.lastIndex) Icons.Default.CheckCircle else Icons.Default.ReceiptLong,
                            contentDescription = null,
                            tint = if (index == timeline.lastIndex) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.width(10.dp))
                        Column {
                            Text(label, style = MaterialTheme.typography.labelLarge)
                            Text(formatStayTimestamp(timestamp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                Text(
                    when (booking.status) {
                        "refunded" -> "Refund recorded in the payment ledger."
                        "refund_pending" -> "Refund is pending; no replacement booking is created."
                        "cancelled" -> "No refund has been issued for this cancellation."
                        else -> "No refund event is recorded for the current state."
                    },
                    modifier = Modifier.testTag("booking_refund_state"),
                )
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onShareReference, modifier = Modifier.weight(1f).testTag("btn_share_booking_reference")) {
                Text("Share reference")
            }
            OutlinedButton(onClick = onBack, modifier = Modifier.weight(1f)) { Text("Back to stays") }
        }
    }
}

private fun bookingStatusLabel(status: String): String = when (status) {
    "pending_payment" -> "Payment needed"
    "refund_pending" -> "Refund processing"
    else -> status.replace('_', ' ').replaceFirstChar { it.uppercase() }
}

private fun bookingStatusTone(status: String): WorldStatusTone = when (status) {
    "confirmed", "paid" -> WorldStatusTone.SUCCESS
    "cancelled", "refunded" -> WorldStatusTone.CRITICAL
    "pending_payment", "refund_pending" -> WorldStatusTone.WARNING
    else -> WorldStatusTone.NEUTRAL
}

private fun bookingAccent(status: String): Color = when (status) {
    "confirmed", "paid" -> Color(0xFF1459A6)
    "cancelled", "refunded" -> Color(0xFFBA1A1A)
    "pending_payment", "refund_pending" -> Color(0xFF9A5B13)
    else -> Color(0xFF5B6472)
}

internal fun bookingConfirmationNumber(orderHandle: String, bookingId: Long): String {
    val source = orderHandle.ifBlank { "booking:$bookingId" }
    val token = source.hashCode().toUInt().toString(16).padStart(8, '0').takeLast(8).uppercase(Locale.US)
    return "ST-$token"
}

internal fun formatStayDate(value: String): String = runCatching {
    LocalDate.parse(value).format(DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US))
}.getOrDefault(value)

internal fun formatStayTimestamp(value: Long): String = runCatching {
    DateTimeFormatter.ofPattern("MMM d, yyyy · h:mm a 'UTC'", Locale.US)
        .withZone(ZoneOffset.UTC)
        .format(Instant.ofEpochMilli(value))
}.getOrDefault("Time unavailable")

private fun String.bookingNoteSummary(): String {
    return runCatching {
        val obj = JSONObject(this)
        listOf(
            "Trip: ${obj.optString("trip_type", "")}",
            "Usual: ${obj.optString("usual_price_per_night", "")}",
            "Threshold: ${obj.optString("price_alert_threshold", "")}",
            "Current quote: ${obj.optString("current_price_per_night", "")}",
            "Availability: ${obj.optString("availability", "")}",
            "Policy: ${obj.optString("cancellation_policy", "")}"
        ).filter { !it.endsWith(": ") }.joinToString(" | ")
    }.getOrDefault(this)
}

private fun Hotel.amenityNames(): List<String> = runCatching {
    val values = JSONArray(amenities)
    (0 until values.length()).map { values.optString(it) }.filter { it.isNotBlank() }
}.getOrElse {
    amenities.removePrefix("[").removeSuffix("]").split(',')
        .map { it.trim().trim('"') }
        .filter { it.isNotBlank() }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HotelSubscriptionsScreen(hotels: List<Hotel>, onBack: () -> Unit,
    onOpen: (Hotel) -> Unit, onUnfollow: (Hotel) -> Unit) {
    BackHandler(onBack = onBack)
    Scaffold(topBar = { TopAppBar(title = { Text("My subscriptions") }, navigationIcon = {
        IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
    }) }, modifier = Modifier.testTag("hotel_screen_subscriptions")) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(18.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            item { WorldAppHeader(eyebrow = "Stay · Hotel updates", title = "Keep an eye on your stays",
                subtitle = "${hotels.size} followed hotels · property price and availability updates") }
            if (hotels.isEmpty()) item {
                Text("No hotel subscriptions yet. Open a hotel and turn on price and availability alerts.")
                TextButton(onClick = onBack) { Text("Explore hotels") }
            }
            items(hotels, key = { it.hotel_id }) { hotel ->
                WorldSurfaceCard(Modifier.fillMaxWidth().testTag("subscribed_hotel_${hotel.hotel_id}"), onClick = { onOpen(hotel) }) {
                    Column {
                        HotelPhoto(hotel, Modifier.fillMaxWidth().height(146.dp))
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(hotel.name, style = MaterialTheme.typography.titleLarge)
                            Text("${hotel.location} · ★ ${hotel.rating}")
                            Text("From $${hotel.price_per_night.toInt()} / night", style = MaterialTheme.typography.titleMedium)
                            Text(if (hotel.is_available && hotel.available_rooms > 0) "Rooms available" else "Currently unavailable")
                            Text("Hotel-wide updates. Choose dates in details to check your stay.", style = MaterialTheme.typography.bodySmall)
                            TextButton(onClick = { onUnfollow(hotel) }) { Text("Unfollow hotel") }
                        }
                    }
                }
            }
        }
    }
}
