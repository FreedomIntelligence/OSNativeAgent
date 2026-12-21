package com.dynamicworld.payment

import android.app.Application
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AccountBalanceWallet
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CreditCard
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.ReceiptLong
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.dynamicworld.payment.database.PaymentDatabase
import com.dynamicworld.payment.database.entities.*
import com.dynamicworld.payment.domain.PaymentDomainService
import com.dynamicworld.designsystem.WorldAppHeader
import com.dynamicworld.designsystem.WorldAppKind
import com.dynamicworld.designsystem.WorldEmptyState
import com.dynamicworld.designsystem.WorldStatusPill
import com.dynamicworld.designsystem.WorldStatusTone
import com.dynamicworld.designsystem.WorldSurfaceCard
import com.dynamicworld.designsystem.WorldTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private var requestedOrderHandle by mutableStateOf("")
    private var checkoutRequestGeneration by mutableLongStateOf(0L)

    override fun onResume() {
        super.onResume()
        lifecycleScope.launch(Dispatchers.IO) { PaymentDomainService(applicationContext).reconcileCallbacks() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrderHandle = savedInstanceState?.getString(STATE_ORDER_HANDLE)
            ?: intent.getStringExtra("order_handle").orEmpty().trim()
        checkoutRequestGeneration = savedInstanceState?.getLong(STATE_REQUEST_GENERATION) ?: 0L
        setContent {
            WorldTheme(WorldAppKind.COMMERCE) {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    PaymentApp(
                        initialOrderHandle = requestedOrderHandle,
                        launchRequestGeneration = checkoutRequestGeneration,
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        requestedOrderHandle = intent.getStringExtra("order_handle").orEmpty().trim()
        // A repeated request for the same order still means the caller wants
        // that checkout brought back into view, rather than an old wallet page.
        checkoutRequestGeneration += 1L
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(STATE_ORDER_HANDLE, requestedOrderHandle)
        outState.putLong(STATE_REQUEST_GENERATION, checkoutRequestGeneration)
        super.onSaveInstanceState(outState)
    }

    private companion object {
        const val STATE_ORDER_HANDLE = "payment.requested_order_handle"
        const val STATE_REQUEST_GENERATION = "payment.checkout_request_generation"
    }
}

data class PaymentHistoryEntry(
    val checkout: PendingPayment,
    val payment: Payment?,
    val method: PaymentMethod?,
    val receipt: OperationReceipt?,
    val refundedMinor: Long = 0L,
)

/** A settled checkout is a receipt, never an unpaid/closed review screen. */
internal fun settledCheckoutRecord(
    checkout: PendingPayment?,
    history: List<PaymentHistoryEntry>,
): PaymentHistoryEntry? {
    if (checkout?.status != "paid") return null
    // Checkout and history flows can reach Compose in different frames. The
    // committed checkout already proves settlement while receipt details load.
    return history.firstOrNull { it.checkout.checkout_id == checkout.checkout_id }
        ?.copy(checkout = checkout)
        ?: PaymentHistoryEntry(checkout, null, null, null)
}

/** Reopening a settled order must select its receipt, never an older unpaid attempt. */
internal fun requestedCheckout(
    orderHandle: String,
    checkouts: List<PendingPayment>,
): PendingPayment? {
    val handle = orderHandle.trim().takeIf { it.isNotEmpty() } ?: return null
    val matching = checkouts.filter { it.order_handle == handle }
    // Legacy merchant launches carry only a local order handle. If two Apps
    // reuse it, show the wallet rather than opening an unrelated charge.
    if (matching.map { it.source_app }.distinct().size > 1) return null
    return matching.maxWithOrNull(
        compareBy<PendingPayment> { it.created_at }
            .thenBy { it.updated_at }
            .thenBy { it.checkout_id },
    )
}

class PaymentViewModel(app: Application, private val db: PaymentDatabase) : AndroidViewModel(app) {
    private val domain = PaymentDomainService(app, db)
    private val _pending = MutableStateFlow<List<PendingPayment>>(emptyList())
    val pending: StateFlow<List<PendingPayment>> = _pending
    private val _checkouts = MutableStateFlow<List<PendingPayment>>(emptyList())
    val checkouts: StateFlow<List<PendingPayment>> = _checkouts
    private val _methods = MutableStateFlow<List<PaymentMethod>>(emptyList())
    val methods: StateFlow<List<PaymentMethod>> = _methods
    private val _history = MutableStateFlow<List<PaymentHistoryEntry>>(emptyList())
    val history: StateFlow<List<PaymentHistoryEntry>> = _history

    fun refresh() {
        viewModelScope.launch(Dispatchers.IO) { reload() }
    }

    private suspend fun reload() {
        val runtime = db.appRuntimeStateDao().getAll().associate { it.key to it.value }
        val allCheckouts = db.pendingPaymentDao().getAll()
        val allMethods = db.paymentMethodDao().getAll()
        val allReceipts = db.operationReceiptDao().getAll()
        val receiptById = allReceipts.associateBy { it.receipt_id }
        val latestReceiptByCheckout = allReceipts
            .filter { it.checkout_id.isNotBlank() }
            .groupBy { it.checkout_id }
            .mapValues { (_, values) -> values.maxBy { it.created_at } }
        val paymentByCheckout = db.paymentDao().getAll().associateBy { it.checkout_id }
        val methodById = allMethods.associateBy { it.method_id }
        _checkouts.value = allCheckouts
        _pending.value = allCheckouts
            .filter { it.status == "pending" }
            .sortedWith(compareBy<PendingPayment> {
                if (it.expires_at > 0L) it.expires_at else Long.MAX_VALUE
            }.thenByDescending { it.created_at })
        _methods.value = allMethods
        _history.value = allCheckouts
            .filter { it.status != "pending" || paymentByCheckout[it.checkout_id] != null }
            .sortedByDescending { it.updated_at }
            .map { checkout ->
                val payment = paymentByCheckout[checkout.checkout_id]
                PaymentHistoryEntry(
                    checkout = checkout,
                    payment = payment,
                    refundedMinor = payment?.let { runtime["refunded_minor_v1:${it.payment_id}"]?.toLongOrNull() } ?: 0L,
                    method = payment?.let { methodById[it.method_id] },
                    receipt = payment?.let { receiptById[it.receipt_id] }
                        ?: latestReceiptByCheckout[checkout.checkout_id],
                )
            }
    }

    /** There is intentionally no programmatic or unconfirmed settlement path. */
    fun confirm(
        payment: PendingPayment,
        method: PaymentMethod?,
        onResult: (successful: Boolean, message: String) -> Unit,
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            val outcome = domain.confirm(payment.checkout_id, payment.version, method?.method_id)
            val result = when (outcome) {
                is PaymentDomainService.ConfirmOutcome.Committed ->
                    true to "Payment confirmed"
                is PaymentDomainService.ConfirmOutcome.Replayed ->
                    true to "Payment was already confirmed"
                is PaymentDomainService.ConfirmOutcome.Rejected ->
                    false to "Payment rejected: ${outcome.code.replace('_', ' ')}"
            }
            reload()
            withContext(Dispatchers.Main) { onResult(result.first, result.second) }
        }
    }

    fun retry(
        checkout: PendingPayment,
        onResult: (successful: Boolean, message: String) -> Unit,
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            val outcome = domain.retry(checkout.checkout_id, checkout.version)
            val result = when (outcome) {
                is PaymentDomainService.RetryOutcome.Ready ->
                    true to "Checkout is ready to try again"
                is PaymentDomainService.RetryOutcome.Rejected ->
                    false to "Retry unavailable: ${outcome.code.replace('_', ' ')}"
            }
            reload()
            withContext(Dispatchers.Main) { onResult(result.first, result.second) }
        }
    }

    fun setDefault(methodId: String, onResult: (Boolean, String) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val outcome = domain.setDefaultMethod(methodId)
            val result = when (outcome) {
                is PaymentDomainService.DefaultMethodOutcome.Changed ->
                    true to "Default payment method updated"
                is PaymentDomainService.DefaultMethodOutcome.Replayed ->
                    true to "This is already the default"
                is PaymentDomainService.DefaultMethodOutcome.Rejected ->
                    false to outcome.code.replace('_', ' ')
            }
            reload()
            withContext(Dispatchers.Main) { onResult(result.first, result.second) }
        }
    }
}

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
fun PaymentApp(initialOrderHandle: String = "", launchRequestGeneration: Long = 0L) {
    val context = LocalContext.current
    val app = context.applicationContext as Application
    val db = remember { PaymentDatabase.getDatabase(context) }
    val vm: PaymentViewModel = viewModel(factory = object : androidx.lifecycle.ViewModelProvider.Factory {
        override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T {
            @Suppress("UNCHECKED_CAST") return PaymentViewModel(app, db) as T
        }
    })
    LaunchedEffect(Unit) {
        // A business app may raise a checkout immediately before launching
        // this Activity. Polling while this small screen is visible makes the
        // hand-off deterministic even when the protected broadcast is still
        // being delivered by the system.
        while (true) {
            vm.refresh()
            delay(400)
        }
    }
    // Re-query whenever the app returns to the foreground (e.g. another app
    // launched the payment checkout while this Activity was already running).
    val lifecycleOwner = androidx.compose.ui.platform.LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) vm.refresh()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val nav = rememberNavController()
    val pending by vm.pending.collectAsState()
    val checkouts by vm.checkouts.collectAsState()
    val methods by vm.methods.collectAsState()
    val history by vm.history.collectAsState()
    var launchPrepared by rememberSaveable(initialOrderHandle, launchRequestGeneration) { mutableStateOf(false) }
    var autoOpenedCheckout by rememberSaveable(initialOrderHandle, launchRequestGeneration) { mutableStateOf(false) }
    LaunchedEffect(checkouts, initialOrderHandle, launchRequestGeneration) {
        if (autoOpenedCheckout) return@LaunchedEffect
        if (!launchPrepared) {
            nav.navigate("checkouts") {
                popUpTo("checkouts") { inclusive = true }
                launchSingleTop = true
            }
            launchPrepared = true
        }
        if (initialOrderHandle.isBlank()) {
            autoOpenedCheckout = true
            return@LaunchedEffect
        }
        // The signed merchant broadcast may still be in flight. Keep waiting
        // for this exact order, without falling back to another pending item.
        requestedCheckout(initialOrderHandle, checkouts)?.let { checkout ->
            autoOpenedCheckout = true
            nav.navigate("pay/${checkout.checkout_id}") { launchSingleTop = true }
        }
    }

    NavHost(nav, startDestination = "checkouts",
        modifier = Modifier.semantics { testTagsAsResourceId = true }) {
        composable("checkouts") {
            WalletHomeScreen(
                pending = pending,
                history = history,
                methods = methods,
                onReview = { nav.navigate("pay/${it.checkout_id}") },
                onReceipt = { nav.navigate("transaction_detail/${it.checkout.checkout_id}") },
                onRetry = { checkout, onResult -> vm.retry(checkout, onResult) },
                onRetryReady = { nav.navigate("pay/${it.checkout_id}") },
                onSettings = { nav.navigate("wallet_settings") },
                onMethod = { nav.navigate("payment_method_detail/${it.method_id}") },
            )
        }
        composable("pay/{checkoutId}") { entry ->
            val cid = entry.arguments?.getString("checkoutId") ?: ""
            val p = checkouts.firstOrNull { it.checkout_id == cid }
            val settled = settledCheckoutRecord(p, history)
            val closeReview: () -> Unit = {
                // A confirmation begun on order A can finish after a new
                // merchant intent opened B. Its callback must not close B.
                if (nav.currentBackStackEntry?.id == entry.id) nav.popBackStack()
            }
            if (settled != null) {
                PaymentReceiptScreen(record = settled, onBack = closeReview)
            } else {
                PaymentReviewScreen(
                    payment = p,
                    methods = methods,
                    onBack = closeReview,
                    onConfirm = { checkout, method, onResult -> vm.confirm(checkout, method, onResult) },
                )
            }
        }
        composable("receipt/{paymentId}") { entry ->
            val checkoutId = entry.arguments?.getString("paymentId").orEmpty()
            val record = history.firstOrNull { it.checkout.checkout_id == checkoutId }
            PaymentReceiptScreen(record = record, onBack = { nav.popBackStack() })
        }
        composable("transaction_detail/{paymentId}") { entry ->
            val checkoutId = entry.arguments?.getString("paymentId").orEmpty()
            val record = history.firstOrNull { it.checkout.checkout_id == checkoutId }
            PaymentTransactionDetailScreen(record = record, onNavigateBack = { nav.popBackStack() })
        }
        composable("wallet_settings") {
            WalletSettingsScreen(methods = methods, onNavigateBack = { nav.popBackStack() }, onMethod = { nav.navigate("payment_method_detail/${it.method_id}") })
        }
        composable("payment_method_detail/{methodId}") { entry ->
            val methodId = entry.arguments?.getString("methodId").orEmpty()
            PaymentMethodDetailScreen(
                method = methods.firstOrNull { it.method_id == methodId },
                onNavigateBack = { nav.popBackStack() },
                onSetDefault = { methodId, onResult -> vm.setDefault(methodId, onResult) },
            )
        }
    }
}

@Composable
private fun WalletHomeScreen(
    pending: List<PendingPayment>,
    history: List<PaymentHistoryEntry>,
    methods: List<PaymentMethod>,
    onReview: (PendingPayment) -> Unit,
    onReceipt: (PaymentHistoryEntry) -> Unit,
    onRetry: (PendingPayment, (Boolean, String) -> Unit) -> Unit,
    onRetryReady: (PendingPayment) -> Unit,
    onSettings: () -> Unit,
    onMethod: (PaymentMethod) -> Unit,
) {
    var section by remember { mutableStateOf("pending") }
    val context = LocalContext.current
    val deviceSecure = remember(context) {
        (context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isDeviceSecure
    }
    val defaultMethod = methods.firstOrNull { it.is_default } ?: methods.firstOrNull()
    val groupedHistory = remember(history) {
        history.groupBy {
            activityDayLabel(it.payment?.created_at ?: it.checkout.updated_at)
        }.entries.toList()
    }
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            WalletBottomBar(
                selected = section,
                pendingCount = pending.size,
                onPending = { section = "pending" },
                onHistory = { section = "history" },
            )
        },
    ) { scaffoldPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(scaffoldPadding)
                .testTag(if (section == "pending") "checkout_list" else "payment_history"),
            contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            if (section == "pending") "Wallet" else "Activity",
                            style = MaterialTheme.typography.headlineLarge,
                        )
                        Text(
                            if (section == "pending") {
                                "Cards and trusted checkout requests"
                            } else {
                                "Payments, refunds and failed attempts"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton(onClick = onSettings, modifier = Modifier.testTag("btn_wallet_settings")) {
                        Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer) {
                            Icon(
                                Icons.Default.Settings,
                                contentDescription = "Wallet settings",
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.padding(12.dp),
                            )
                        }
                    }
                }
            }
            if (section == "pending") item {
                WalletCredential(
                    method = defaultMethod,
                    methodCount = methods.size,
                    deviceSecure = deviceSecure,
                    onClick = { defaultMethod?.let(onMethod) },
                )
            }
            item {
                Row(
                    Modifier.fillMaxWidth().padding(top = if (section == "pending") 2.dp else 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column {
                        Text(
                            if (section == "pending") "Payment requests" else "Recent",
                            style = MaterialTheme.typography.titleLarge,
                        )
                        Text(
                            if (section == "pending") {
                                "Nothing moves until you confirm"
                            } else {
                                "Newest transactions first"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    WorldStatusPill(
                        if (section == "pending") "${pending.size} pending" else "${history.size} records",
                        if (pending.isNotEmpty() && section == "pending") WorldStatusTone.WARNING else WorldStatusTone.NEUTRAL,
                    )
                }
            }
            if (section == "pending") {
                if (pending.isEmpty()) {
                    item {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            modifier = Modifier.fillMaxWidth().testTag("wallet_empty_requests"),
                        ) {
                            Row(
                                Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Surface(
                                    shape = CircleShape,
                                    color = Color(0xFFD7F4E3),
                                    contentColor = Color(0xFF075C3D),
                                ) {
                                    Icon(
                                        Icons.Default.Check,
                                        contentDescription = null,
                                        modifier = Modifier.padding(9.dp).size(18.dp),
                                    )
                                }
                                Spacer(Modifier.width(12.dp))
                                Column {
                                    Text("No requests waiting", style = MaterialTheme.typography.titleMedium)
                                    Text(
                                        "New verified app requests will appear here.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                } else {
                    items(pending, key = { it.checkout_id }) { checkout ->
                        PendingCheckoutCard(checkout, onReview)
                    }
                }
                if (history.isNotEmpty()) {
                    item(key = "wallet_recent_header") {
                        Row(
                            Modifier.fillMaxWidth().padding(top = 4.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column {
                                Text("Recent activity", style = MaterialTheme.typography.titleLarge)
                                Text(
                                    "Payments and refunds from this wallet",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            TextButton(
                                onClick = { section = "history" },
                                modifier = Modifier.testTag("btn_wallet_view_all_activity"),
                            ) { Text("View all") }
                        }
                    }
                    items(
                        items = history.take(2),
                        key = { "wallet_recent_${it.checkout.checkout_id}" },
                    ) { record ->
                        PaymentHistoryCard(
                            record,
                            onReceipt,
                            onRetry,
                            onRetryReady,
                            distinguishSameMerchant = true,
                        )
                    }
                }
            } else {
                if (history.isEmpty()) {
                    item {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                "No payment activity yet",
                                modifier = Modifier.padding(17.dp),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                } else {
                    groupedHistory.forEach { (date, records) ->
                        item(key = "activity_date_$date") {
                            Text(
                                date,
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 2.dp),
                            )
                        }
                        items(records, key = { it.checkout.checkout_id }) { record ->
                            PaymentHistoryCard(record, onReceipt, onRetry, onRetryReady)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun WalletCredential(
    method: PaymentMethod?,
    methodCount: Int,
    deviceSecure: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = Color(0xFF163C32),
        contentColor = Color.White,
        shadowElevation = 5.dp,
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(1.586f)
            .testTag("wallet_default_credential")
            .clickable(enabled = method != null, onClick = onClick),
    ) {
        Column(
            Modifier.fillMaxSize().padding(20.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(verticalAlignment = Alignment.Top) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = Color(0xFFC9B66A),
                    modifier = Modifier.size(width = 38.dp, height = 29.dp),
                ) {}
                Spacer(Modifier.weight(1f))
                Text(
                    method?.type?.uppercase() ?: "WALLET",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(
                    "••••  ••••  ••••  ${method?.card_last4 ?: "—"}",
                    style = MaterialTheme.typography.headlineSmall,
                    letterSpacing = 1.3.sp,
                )
                Text(
                    method?.label?.ifBlank { "Payment card" } ?: "No payment method",
                    style = MaterialTheme.typography.titleMedium,
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Lock, contentDescription = null, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(6.dp))
                Text(
                    when {
                        method == null -> "Add a method in settings"
                        deviceSecure -> "Protected by device lock"
                        else -> "Device lock needed"
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = if (deviceSecure || method == null) {
                        Color.White.copy(alpha = 0.78f)
                    } else {
                        Color(0xFFFFD6A5)
                    },
                )
                Spacer(Modifier.weight(1f))
                if (method != null) {
                    Text(
                        if (methodCount > 1) "Default · $methodCount cards" else "Default",
                        style = MaterialTheme.typography.labelMedium,
                        color = Color.White.copy(alpha = 0.78f),
                    )
                }
            }
        }
    }
}

@Composable
private fun WalletBottomBar(
    selected: String,
    pendingCount: Int,
    onPending: () -> Unit,
    onHistory: () -> Unit,
) {
    NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
        NavigationBarItem(
            selected = selected == "pending",
            onClick = onPending,
            icon = { Icon(Icons.Default.Home, contentDescription = null) },
            label = { Text(if (pendingCount > 0) "Requests ($pendingCount)" else "Requests") },
            modifier = Modifier.testTag("nav_pending_payments"),
        )
        NavigationBarItem(
            selected = selected == "history",
            onClick = onHistory,
            icon = { Icon(Icons.Default.History, contentDescription = null) },
            label = { Text("Activity") },
            modifier = Modifier.testTag("nav_payment_history"),
        )
    }
}

@Composable
private fun PendingCheckoutCard(
    checkout: PendingPayment,
    onReview: (PendingPayment) -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 1.dp,
        shadowElevation = 1.dp,
        onClick = { onReview(checkout) },
        modifier = Modifier.fillMaxWidth()
            .testTag("checkout_${checkout.checkout_id}"),
    ) {
        Row(
            Modifier.padding(horizontal = 15.dp, vertical = 13.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            MerchantAvatar(checkout.merchant)
            Spacer(Modifier.width(11.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(checkout.merchant, style = MaterialTheme.typography.titleMedium)
                Text(
                    "${friendlySource(checkout.source_app)} · ${referenceLabel(checkout.source_app)} ${publicReference(checkout.source_app, checkout.order_handle)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("order_reference_${checkout.checkout_id}"),
                )
                checkout.expires_at.takeIf { it > 0 }?.let {
                    Text(
                        "Expires ${formatTimestamp(it)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            Column(horizontalAlignment = Alignment.End) {
                Text(formatCurrency(checkout.amount), style = MaterialTheme.typography.titleLarge)
                Text(
                    "Review ›",
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.testTag("nav_review_${checkout.checkout_id}"),
                )
            }
        }
    }
}

@Composable
private fun PaymentHistoryCard(
    record: PaymentHistoryEntry,
    onReceipt: (PaymentHistoryEntry) -> Unit,
    onRetry: (PendingPayment, (Boolean, String) -> Unit) -> Unit,
    onRetryReady: (PendingPayment) -> Unit,
    distinguishSameMerchant: Boolean = false,
) {
    val checkout = record.checkout
    val payment = record.payment
    val status = payment?.status ?: checkout.status
    var retrying by remember(checkout.checkout_id, checkout.version) { mutableStateOf(false) }
    var retryError by remember(checkout.checkout_id, checkout.version) { mutableStateOf<String?>(null) }
    com.dynamicworld.designsystem.WorldErrorDialog(retryError, "Payment retry unavailable")
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth().testTag("payment_history_${checkout.checkout_id}"),
    ) {
        Column {
            Row(
                Modifier.padding(start = 13.dp, top = 12.dp, end = 8.dp, bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                MerchantAvatar(checkout.merchant)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(checkout.merchant, style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (distinguishSameMerchant) {
                            buildString {
                                append(referenceLabel(checkout.source_app))
                                append(" ")
                                append(publicReference(checkout.source_app, checkout.order_handle))
                                record.method?.let {
                                    append(" · ")
                                    append(it.label.ifBlank { it.type })
                                    append(" •••• ")
                                    append(it.card_last4)
                                }
                            }
                        } else {
                            record.method?.let { "${it.label.ifBlank { it.type }} •••• ${it.card_last4}" }
                                ?: friendlySource(checkout.source_app)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        paymentStatusLabel(status),
                        style = MaterialTheme.typography.labelMedium,
                        color = paymentStatusColor(status),
                        modifier = Modifier.testTag("payment_status_${checkout.checkout_id}"),
                    )
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text(formatCurrency(payment?.amount ?: checkout.amount), style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (distinguishSameMerchant) {
                            formatActivityDate(payment?.created_at ?: checkout.updated_at)
                        } else {
                            formatActivityTime(payment?.created_at ?: checkout.updated_at)
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.width(3.dp))
                if (status == "declined") {
                    TextButton(
                        enabled = !retrying,
                        contentPadding = PaddingValues(horizontal = 7.dp),
                        onClick = {
                            retrying = true
                            retryError = null
                            onRetry(checkout) { successful, message ->
                                retrying = false
                                if (successful) onRetryReady(checkout) else retryError = message
                            }
                        },
                        modifier = Modifier.testTag("btn_retry_payment_${checkout.checkout_id}"),
                    ) { Text(if (retrying) "…" else "Retry") }
                } else {
                    IconButton(
                        onClick = { onReceipt(record) },
                        modifier = Modifier.testTag("nav_receipt_${checkout.checkout_id}"),
                    ) { Text("›", style = MaterialTheme.typography.headlineSmall) }
                }
            }
            retryError?.let {
                Text(
                    it,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(start = 63.dp, end = 12.dp, bottom = 8.dp),
                )
            }
        }
    }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
private fun PaymentReviewScreen(
    payment: PendingPayment?,
    methods: List<PaymentMethod>,
    onBack: () -> Unit,
    onConfirm: (PendingPayment, PaymentMethod?, (Boolean, String) -> Unit) -> Unit,
) {
    val context = LocalContext.current
    val deviceSecure = remember(context) {
        (context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isDeviceSecure
    }
    val defaultMethod = methods.firstOrNull { it.is_default } ?: methods.firstOrNull()
    var selectedMethodId by remember(payment?.checkout_id, methods) {
        mutableStateOf(defaultMethod?.method_id.orEmpty())
    }
    var confirming by remember(payment?.checkout_id) { mutableStateOf(false) }
    var errorMessage by remember(payment?.checkout_id) { mutableStateOf<String?>(null) }
    com.dynamicworld.designsystem.WorldErrorDialog(errorMessage, "Payment not completed")
    var credentialRequest by remember(payment?.checkout_id) {
        mutableStateOf<Pair<PendingPayment, PaymentMethod?>?>(null)
    }
    val credentialLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val request = credentialRequest
        credentialRequest = null
        if (request == null) return@rememberLauncherForActivityResult
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            onConfirm(request.first, request.second) { successful, message ->
                confirming = false
                if (successful) onBack() else errorMessage = message
            }
        } else {
            confirming = false
            errorMessage = "Android device credential was not approved; payment was not submitted."
        }
    }
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text("Review payment") },
                navigationIcon = {
                    IconButton(onClick = onBack, modifier = Modifier.testTag("nav_cancel_review")) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
            )
        },
        bottomBar = {
            if (payment?.status == "pending") {
                val selectedMethod = methods.firstOrNull { it.method_id == selectedMethodId }
                Surface(
                    color = MaterialTheme.colorScheme.surface,
                    shadowElevation = 8.dp,
                ) {
                    Column(
                        Modifier.fillMaxWidth()
                            .navigationBarsPadding()
                            .padding(horizontal = 18.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        errorMessage?.let {
                            Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("payment_error"))
                        }
                        Button(
                            enabled = !confirming && selectedMethod != null,
                            onClick = {
                                confirming = true
                                errorMessage = null
                                if (deviceSecure) {
                                    val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
                                    val intent = keyguard.createConfirmDeviceCredentialIntent(
                                        "Confirm payment",
                                        "Approve ${formatCurrency(payment.amount)} to ${payment.merchant}",
                                    )
                                    if (intent == null) {
                                        confirming = false
                                        errorMessage = "Android could not open device credential confirmation; payment was not submitted."
                                    } else {
                                        credentialRequest = payment to selectedMethod
                                        credentialLauncher.launch(intent)
                                    }
                                } else {
                                    onConfirm(payment, selectedMethod) { successful, message ->
                                        confirming = false
                                        if (successful) onBack() else errorMessage = message
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxWidth().height(54.dp).testTag("btn_confirm_payment"),
                        ) {
                            Icon(Icons.Default.Lock, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text(if (confirming) "Confirming…" else "Pay ${formatCurrency(payment.amount)}")
                        }
                        Text(
                            if (deviceSecure) {
                                "Android device credential approval is required before this payment is submitted."
                            } else {
                                "No secure Android device lock is configured; this explicit approval is recorded as the payment boundary."
                            },
                            modifier = Modifier.fillMaxWidth(),
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        },
    ) { scaffoldPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(scaffoldPadding),
            contentPadding = PaddingValues(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (payment == null) {
                item {
                    WorldSurfaceCard(Modifier.fillMaxWidth()) {
                        WorldEmptyState("Checkout not found", "The request may have expired or been removed.")
                    }
                }
            } else if (payment.status != "pending") {
                item {
                    WorldAppHeader(
                        eyebrow = if (payment.status == "declined") "Payment declined" else "Checkout closed",
                        title = payment.merchant,
                        subtitle = "${friendlySource(payment.source_app)} · ${referenceLabel(payment.source_app)} ${publicReference(payment.source_app, payment.order_handle)}",
                        trailing = {
                            WorldStatusPill(
                                paymentStatusLabel(payment.status),
                                WorldStatusTone.CRITICAL,
                            )
                        },
                    )
                }
                item {
                    WorldSurfaceCard(Modifier.fillMaxWidth()) {
                        Row(
                            Modifier.fillMaxWidth().padding(20.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            MerchantAvatar(payment.merchant, large = true)
                            Spacer(Modifier.width(16.dp))
                            Column(Modifier.weight(1f)) {
                                Text("Amount requested", color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(
                                    formatCurrency(payment.amount),
                                    style = MaterialTheme.typography.displaySmall,
                                    modifier = Modifier.testTag("closed_checkout_amount"),
                                )
                                Text(
                                    "No payment was completed",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }
                }
                item {
                    WorldSurfaceCard(
                        Modifier.fillMaxWidth().testTag("closed_checkout_lifecycle"),
                    ) {
                        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("What happened", style = MaterialTheme.typography.titleLarge)
                            Text(
                                payment.status_reason.ifBlank { "This checkout is no longer available." },
                                style = MaterialTheme.typography.bodyLarge,
                            )
                            Text(
                                if (payment.status == "declined") {
                                    "You can retry this request from Activity while its terms remain valid. A retry requires another explicit payment approval."
                                } else {
                                    "This request can no longer be paid. Its final state is retained in Activity."
                                },
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Divider()
                            ReceiptLine("Requested", formatTimestamp(payment.created_at))
                            ReceiptLine(if (payment.status == "declined") "Declined" else "Closed", formatTimestamp(payment.updated_at))
                            payment.expires_at.takeIf { it > 0 }?.let {
                                ReceiptLine(if (payment.status == "expired") "Terms expired" else "Terms expire", formatTimestamp(it))
                            }
                        }
                    }
                }
                item {
                    OutlinedButton(
                        onClick = onBack,
                        modifier = Modifier.fillMaxWidth().height(52.dp)
                            .testTag("nav_payment_status_back"),
                    ) {
                        Icon(Icons.Default.History, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text("Back to activity")
                    }
                }
                item {
                    Text(
                        "This request remains available in Activity after you leave or restart the app.",
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                item {
                    WorldAppHeader(
                        eyebrow = "Secure checkout",
                        title = payment.merchant,
                        subtitle = "Requested by ${friendlySource(payment.source_app)} for ${referenceLabel(payment.source_app).lowercase()} ${shortHandle(payment.order_handle)}",
                        trailing = { WorldStatusPill("Not paid", WorldStatusTone.WARNING) },
                    )
                }
                item {
                    WorldSurfaceCard(Modifier.fillMaxWidth()) {
                        Column(
                            Modifier.fillMaxWidth().padding(22.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            MerchantAvatar(payment.merchant, large = true)
                            Spacer(Modifier.height(12.dp))
                            Text("Amount due", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(
                                formatCurrency(payment.amount),
                                style = MaterialTheme.typography.displaySmall,
                                modifier = Modifier.testTag("pay_amount"),
                            )
                            Text("USD", style = MaterialTheme.typography.labelMedium)
                            Text(
                                "The merchant receives confirmation only after you approve.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                if (payment.order_summary.isNotBlank()) {
                    item {
                        WorldSurfaceCard(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(17.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("Order details", style = MaterialTheme.typography.titleMedium)
                                Text(payment.order_summary, modifier = Modifier.testTag("pay_order_details"))
                            }
                        }
                    }
                }
                item { Text("Pay with", style = MaterialTheme.typography.titleLarge) }
                if (methods.isEmpty()) {
                    item {
                        WorldSurfaceCard(Modifier.fillMaxWidth()) {
                            WorldEmptyState("No payment method", "This checkout cannot be completed until a method is available.")
                        }
                    }
                } else {
                    items(methods, key = { it.method_id }) { method ->
                        PaymentMethodCard(
                            method = method,
                            selected = selectedMethodId == method.method_id,
                            onSelect = { selectedMethodId = method.method_id },
                        )
                    }
                }
                item {
                    WorldSurfaceCard(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(17.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            ReceiptLine("Merchant", payment.merchant)
                            ReceiptLine("Requested by", friendlySource(payment.source_app))
                            ReceiptLine(
                                referenceLabel(payment.source_app),
                                publicReference(payment.source_app, payment.order_handle),
                            )
                            payment.expires_at.takeIf { it > 0 }?.let {
                                ReceiptLine("Expires", formatTimestamp(it))
                            }
                        }
                    }
                }
                item {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = Color(0xFFD7F4E3),
                        contentColor = Color(0xFF075C3D),
                    ) {
                        Row(Modifier.padding(15.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.Lock, contentDescription = null)
                            Spacer(Modifier.width(10.dp))
                            Text(
                                "Verified Android app identity · payment requires this explicit confirmation",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PaymentMethodCard(method: PaymentMethod, selected: Boolean, onSelect: () -> Unit) {
    WorldSurfaceCard(
        Modifier.fillMaxWidth().testTag("payment_method_${method.method_id}"),
        onClick = onSelect,
    ) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                contentColor = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
            ) {
                Icon(Icons.Default.CreditCard, contentDescription = null, modifier = Modifier.padding(10.dp))
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(method.label.ifBlank { method.type.replaceFirstChar { it.titlecase() } }, style = MaterialTheme.typography.titleMedium)
                Text(
                    "${method.type.uppercase()} •••• ${method.card_last4}",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (method.is_default) WorldStatusPill("Default", WorldStatusTone.SUCCESS)
            RadioButton(selected = selected, onClick = onSelect)
        }
    }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
private fun PaymentReceiptScreen(record: PaymentHistoryEntry?, onBack: () -> Unit) {
    Scaffold(
        modifier = Modifier.testTag("payment_receipt"),
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text("Payment details") },
                navigationIcon = {
                    IconButton(onClick = onBack, modifier = Modifier.testTag("nav_receipt_back")) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back to activity")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
            )
        },
    ) { scaffoldPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(scaffoldPadding),
            contentPadding = PaddingValues(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (record == null) {
                item {
                    WorldSurfaceCard(Modifier.fillMaxWidth()) {
                        WorldEmptyState("Receipt not found", "This payment record is no longer available.")
                    }
                }
            } else {
                val checkout = record.checkout
                val payment = record.payment
                val status = payment?.status ?: checkout.status
                item {
                    WorldSurfaceCard(Modifier.fillMaxWidth()) {
                        Column(
                            Modifier.fillMaxWidth().padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Surface(
                                shape = CircleShape,
                                color = if (status in setOf("completed", "paid")) Color(0xFFD7F4E3) else Color(0xFFFFDAD6),
                                contentColor = if (status in setOf("completed", "paid")) Color(0xFF075C3D) else Color(0xFF8C1D18),
                            ) {
                                Icon(
                                    if (status in setOf("completed", "paid")) Icons.Default.Check else Icons.Default.ReceiptLong,
                                    contentDescription = null,
                                    modifier = Modifier.padding(15.dp).size(30.dp),
                                )
                            }
                            Spacer(Modifier.height(14.dp))
                            Text(paymentStatusLabel(status), style = MaterialTheme.typography.titleLarge)
                            Text(checkout.merchant, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(
                                formatCurrency(payment?.amount ?: checkout.amount),
                                style = MaterialTheme.typography.displaySmall,
                                modifier = Modifier.testTag("receipt_amount"),
                            )
                        }
                    }
                }
                item {
                    WorldSurfaceCard(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(11.dp)) {
                            ReceiptLine("Status", paymentStatusLabel(status))
                            if (record.refundedMinor > 0) {
                                ReceiptLine("Refunded", formatCurrency(record.refundedMinor / 100.0))
                                ReceiptLine("Net paid", formatCurrency((payment?.amount ?: checkout.amount) - record.refundedMinor / 100.0))
                            }
                            checkout.status_reason.takeIf { it.isNotBlank() }?.let { ReceiptLine("Reason", it) }
                            ReceiptLine("Date", formatTimestamp(payment?.created_at ?: checkout.updated_at))
                            ReceiptLine("Merchant", checkout.merchant)
                            ReceiptLine("Source app", friendlySource(checkout.source_app))
                            ReceiptLine(
                                referenceLabel(checkout.source_app),
                                publicReference(checkout.source_app, checkout.order_handle),
                            )
                            payment?.let {
                                ReceiptLine(
                                    "Payment method",
                                    "${record.method?.label ?: record.method?.type ?: it.method_id}" +
                                        (record.method?.card_last4?.let { last4 -> " •••• $last4" } ?: ""),
                                )
                                ReceiptLine("Reference", transactionReference(it.payment_id))
                            }
                        }
                    }
                }
                item {
                    OutlinedButton(
                        onClick = onBack,
                        modifier = Modifier.fillMaxWidth().height(50.dp).testTag("nav_receipt_back"),
                    ) { Text("Back to activity") }
                }
            }
        }
    }
}

@Composable
private fun MerchantAvatar(name: String, large: Boolean = false) {
    val initials = name.split(Regex("\\s+"))
        .filter(String::isNotBlank)
        .take(2)
        .joinToString("") { it.take(1).uppercase() }
        .ifBlank { "P" }
    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
    ) {
        Text(
            initials,
            modifier = Modifier.padding(
                horizontal = if (large) 18.dp else 12.dp,
                vertical = if (large) 15.dp else 10.dp,
            ),
            style = if (large) MaterialTheme.typography.headlineMedium else MaterialTheme.typography.titleMedium,
        )
    }
}

@Composable
internal fun ReceiptLine(label: String, value: String) {
    Column {
        Text(label, fontSize = 12.sp, color = Color.Gray)
        Text(value.ifBlank { "—" })
    }
}

internal fun formatCurrency(amount: Double): String = "$%.2f".format(amount)

internal fun friendlySource(sourceApp: String): String = when (sourceApp) {
    "com.dynamicworld.ticketbooking" -> "Roam"
    "com.dynamicworld.hotelbooking" -> "Nook"
    "com.dynamicworld.fooddelivery" -> "Crave"
    "com.dynamicworld.shopping" -> "Luma"
    else -> sourceApp.substringAfterLast('.').replaceFirstChar { it.titlecase() }
}

internal fun referenceLabel(sourceApp: String): String = when (sourceApp) {
    "com.dynamicworld.ticketbooking" -> "Trip"
    "com.dynamicworld.hotelbooking" -> "Booking"
    "com.dynamicworld.fooddelivery", "com.dynamicworld.shopping" -> "Order"
    else -> "Reference"
}

internal fun publicReference(sourceApp: String, handle: String): String = when {
    sourceApp == "com.dynamicworld.fooddelivery" && handle.isNotBlank() ->
        "FD-${handle.filter(Char::isLetterOrDigit).takeLast(8).uppercase()}"
    sourceApp == "com.dynamicworld.hotelbooking" && handle.isNotBlank() ->
        "ST-${handle.hashCode().toUInt().toString(16).padStart(8, '0').takeLast(8).uppercase()}"
    sourceApp == "com.dynamicworld.ticketbooking" && handle.isNotBlank() ->
        "TR-${handle.hashCode().toUInt().toString(16).padStart(8, '0').takeLast(8).uppercase()}"
    else -> shortHandle(handle)
}

private fun shortHandle(handle: String): String = when {
    handle.isBlank() -> "—"
    handle.startsWith("ticket_order_") -> handle.removePrefix("ticket_order_")
        .replace('_', ' ')
        .uppercase()
    handle.startsWith("hotel_booking_") -> "Hotel ${handle.removePrefix("hotel_booking_").replace('_', ' ')}"
    handle.startsWith("shopping_order_") -> "Shopping ${handle.removePrefix("shopping_order_").replace('_', ' ')}"
    handle == "order_roamready_universal_adapter" -> "RRUA-5200"
    handle == "order_roamready_eu_adapter" -> "RREA-5201"
    handle.startsWith("order_") -> handle.removePrefix("order_").split('_')
        .joinToString(" ") { word -> word.replaceFirstChar { it.titlecase() } }
    handle.length <= 18 -> handle
    else -> "…${handle.takeLast(14)}"
}

internal fun transactionReference(paymentId: String): String = when {
    paymentId.isBlank() -> "—"
    paymentId.startsWith("payment_ticket_") -> "Ticket · ${paymentId.removePrefix("payment_ticket_").replace('_', ' ').uppercase()}"
    paymentId.startsWith("payment_hotel_") -> "Hotel · ${paymentId.removePrefix("payment_hotel_").replace('_', ' ').uppercase()}"
    paymentId.startsWith("payment_shop_") -> "Shopping · ${paymentId.removePrefix("payment_shop_").replace('_', ' ').uppercase()}"
    else -> "•••• ${paymentId.takeLast(8).uppercase()}"
}

internal fun paymentStatusLabel(status: String): String = when (status) {
    "completed", "paid" -> "Completed"
    "declined" -> "Declined"
    "expired" -> "Expired"
    "refunded" -> "Refunded"
    "partially_refunded" -> "Partially refunded"
    else -> status.replaceFirstChar { it.titlecase() }
}

@Composable
private fun paymentStatusColor(status: String): Color = when (status) {
    "declined", "expired" -> MaterialTheme.colorScheme.error
    "refunded", "partially_refunded" -> MaterialTheme.colorScheme.tertiary
    else -> MaterialTheme.colorScheme.primary
}

internal fun formatTimestamp(timestamp: Long): String =
    java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT)
        .format(java.util.Date(timestamp))

internal fun activityDayLabel(timestamp: Long): String {
    val target = java.util.Calendar.getInstance().apply { timeInMillis = timestamp }
    val today = java.util.Calendar.getInstance()
    return when {
        target.get(java.util.Calendar.ERA) == today.get(java.util.Calendar.ERA) &&
            target.get(java.util.Calendar.YEAR) == today.get(java.util.Calendar.YEAR) &&
            target.get(java.util.Calendar.DAY_OF_YEAR) == today.get(java.util.Calendar.DAY_OF_YEAR) -> "Today"
        target.get(java.util.Calendar.ERA) == today.get(java.util.Calendar.ERA) &&
            target.get(java.util.Calendar.YEAR) == today.get(java.util.Calendar.YEAR) &&
            target.get(java.util.Calendar.DAY_OF_YEAR) == today.get(java.util.Calendar.DAY_OF_YEAR) - 1 -> "Yesterday"
        else -> java.text.SimpleDateFormat("EEE, MMM d", java.util.Locale.getDefault())
            .format(java.util.Date(timestamp))
    }
}

internal fun formatActivityTime(timestamp: Long): String =
    java.text.SimpleDateFormat("h:mm a", java.util.Locale.getDefault())
        .format(java.util.Date(timestamp))

internal fun formatActivityDate(timestamp: Long): String =
    java.text.SimpleDateFormat("MMM d", java.util.Locale.getDefault())
        .format(java.util.Date(timestamp))
