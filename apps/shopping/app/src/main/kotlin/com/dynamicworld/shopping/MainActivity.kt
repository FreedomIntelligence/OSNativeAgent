@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.ui.ExperimentalComposeUiApi::class,
)

package com.dynamicworld.shopping

import com.dynamicworld.shopping.ui.ProductVisualPolicy
import android.os.Bundle
import androidx.lifecycle.lifecycleScope
import android.content.ComponentName
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material.icons.filled.NotificationsNone
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Backpack
import androidx.compose.material.icons.filled.Cable
import androidx.compose.material.icons.filled.Checkroom
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Luggage
import androidx.compose.material.icons.filled.LocalShipping
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.ReceiptLong
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.ShoppingCart
import androidx.compose.material.icons.filled.Storefront
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.SnackbarDuration
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Divider
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dynamicworld.designsystem.WorldAppHeader
import com.dynamicworld.designsystem.WorldAppKind
import com.dynamicworld.designsystem.WorldEmptyState
import com.dynamicworld.designsystem.WorldSectionHeader
import com.dynamicworld.designsystem.WorldStatusPill
import com.dynamicworld.designsystem.WorldStatusTone
import com.dynamicworld.designsystem.WorldSurfaceCard
import com.dynamicworld.designsystem.WorldTheme
import com.dynamicworld.shopping.database.CartItem
import com.dynamicworld.shopping.database.DeliveryOption
import com.dynamicworld.shopping.database.OrderLine
import com.dynamicworld.shopping.database.Product
import com.dynamicworld.shopping.database.ProductReview
import com.dynamicworld.shopping.database.SearchPreference
import com.dynamicworld.shopping.database.ShoppingAddress
import com.dynamicworld.shopping.database.ShoppingDatabase
import com.dynamicworld.shopping.database.SupportRequest
import com.dynamicworld.shopping.database.ShoppingOrder
import com.dynamicworld.shopping.database.SavedProduct
import com.dynamicworld.shopping.domain.matchesSearch
import com.dynamicworld.shopping.domain.productDeliveryFee
import com.dynamicworld.shopping.domain.productSearchOrder
import com.dynamicworld.shopping.domain.matchesAllSearchTerms
import com.dynamicworld.shopping.domain.ShoppingDomainService
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers

class MainActivity : ComponentActivity() {
    override fun onResume() {
        super.onResume()
        lifecycleScope.launch(Dispatchers.IO) { CommandReceiver.recoverPaymentHandoffs(applicationContext, ShoppingDatabase.get(applicationContext)) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lifecycleScope.launch(Dispatchers.IO) { CommandReceiver.recoverPendingWorldEffects(applicationContext, ShoppingDatabase.get(applicationContext)) }
        setContent {
            WorldTheme(WorldAppKind.COMMERCE) {
                MaterialTheme(colorScheme = lightColorScheme(
                    primary = Color(0xFFFF5000), onPrimary = Color.White,
                    primaryContainer = Color(0xFFFFEBDD), onPrimaryContainer = Color(0xFF8A2A00),
                    secondary = Color(0xFFAE410C), secondaryContainer = Color(0xFFFFEBDD),
                    background = Color(0xFFF5F5F5), surface = Color.White,
                    surfaceVariant = Color(0xFFF3F3F3), onSurface = Color(0xFF202020),
                    onSurfaceVariant = Color(0xFF727272), outline = Color(0xFFE5E5E5),
                )) { ShoppingApp() }
            }
        }
    }
}

private enum class ShoppingTab(val label: String) { SHOP("Shop"), CART("Cart"), ORDERS("Orders"), ACCOUNT("My account") }
private enum class CheckoutStage { REVIEW, ADDRESS, DELIVERY }

@Composable
private fun ShoppingApp() {
    val context = LocalContext.current
    val database = remember { ShoppingDatabase.get(context) }
    val domain = remember { ShoppingDomainService(context, database) }
    val products by database.productDao().observeAll().collectAsState(initial = emptyList())
    val cart by database.cartDao().observeAll().collectAsState(initial = emptyList())
    val orders by database.orderDao().observeAll().collectAsState(initial = emptyList())
    val orderLines by database.orderLineDao().observeAll().collectAsState(initial = emptyList())
    val savedProducts by database.savedProductDao().observeAll().collectAsState(initial = emptyList())
    val reviews by database.productReviewDao().observeAll().collectAsState(initial = emptyList())
    val addresses by database.shoppingAddressDao().observeAll().collectAsState(initial = emptyList())
    val deliveryOptions by database.deliveryOptionDao().observeAll().collectAsState(initial = emptyList())
    val supportRequests by database.supportRequestDao().observeAll().collectAsState(initial = emptyList())
    val savedSearch by database.searchPreferenceDao().observeCurrent().collectAsState(initial = null)
    val searchPreference = savedSearch ?: SearchPreference()
    val scope = rememberCoroutineScope()
    var tab by remember { mutableStateOf(ShoppingTab.SHOP) }
    var checkoutStage by remember { mutableStateOf<CheckoutStage?>(null) }
    var checkoutError by remember { mutableStateOf<String?>(null) }
    com.dynamicworld.designsystem.WorldErrorDialog(checkoutError, "Checkout not created")
    var shopAddressPickerOpen by remember { mutableStateOf(false) }
    var selectedProductId by remember { mutableStateOf<String?>(null) }
    var selectedProductSku by remember { mutableStateOf<String?>(null) }
    var selectedReviewSku by remember { mutableStateOf<String?>(null) }
    var selectedOrderId by remember { mutableStateOf<String?>(null) }
    var savedProductsOpen by remember { mutableStateOf(false) }
    var productDetailFromSaved by remember { mutableStateOf(false) }
    var priceAlertsOpen by remember { mutableStateOf(false) }
    var priceAlertSpec by remember { mutableStateOf<org.json.JSONObject?>(null) }
    val alertSource = remember { com.dynamicworld.shopping.domain.ShoppingAlertSource(context) }
    val changeFavorite = com.dynamicworld.pricealerts.rememberFavoriteActions(alertSource)
    com.dynamicworld.pricealerts.PriceAlertsMenu(alertSource, priceAlertsOpen, { priceAlertsOpen = false }, initialSpec = priceAlertSpec, artwork = { spec ->
        products.firstOrNull { it.sku == spec.optString("offer_id") }?.let { ProductArtwork(it, 0, Modifier.fillMaxSize()) }
    }) { spec ->
        val sku = spec.getString("offer_id")
        scope.launch {
            val product = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { database.productDao().get(sku) }
            if (product != null) { selectedProductId = product.product_id.ifBlank { product.sku }; selectedProductSku = sku }
            else android.widget.Toast.makeText(context, "This product is no longer available", android.widget.Toast.LENGTH_LONG).show()
        }
    }
    if (priceAlertsOpen && priceAlertSpec == null) return
    if (savedProductsOpen) {
        com.dynamicworld.pricealerts.SavedItemsScreen(alertSource,
            onBack = { savedProductsOpen = false },
            onOpen = { spec ->
                products.firstOrNull { it.sku == spec.optString("offer_id") }?.let { product ->
                    productDetailFromSaved = true; savedProductsOpen = false; selectedProductId = product.product_id.ifBlank { product.sku }; selectedProductSku = product.sku
                }
            }, artwork = { offer -> products.firstOrNull { it.sku == offer.optString("offer_id") }?.let { ProductArtwork(it, 0, Modifier.fillMaxSize()) } })
        return
    }
    val openPayment: (String) -> Unit = { orderId ->
        context.startActivity(
            Intent().setComponent(
                ComponentName(
                    "com.dynamicworld.payment",
                    "com.dynamicworld.payment.MainActivity",
                )
            ).putExtra("order_handle", orderId)
        )
    }

    selectedOrderId?.let { orderId ->
        val order = orders.firstOrNull { it.order_id == orderId }
        if (order == null) {
            selectedOrderId = null
        } else {
            OrderDetailScreen(
                order = order,
                lines = orderLines.filter { it.order_id == orderId },
                products = products.associateBy { it.sku },
                supportRequests = supportRequests.filter { it.order_id == orderId },
                onBack = { selectedOrderId = null },
                onCancel = { scope.launch { domain.cancelOrder(orderId, "gui") } },
                onRefund = { reason -> scope.launch {
                    if (!domain.requestRefund(orderId, reason, "gui"))
                        android.widget.Toast.makeText(context, "This order has no settled payment to refund", android.widget.Toast.LENGTH_LONG).show()
                } },
                onSupport = { topic, message -> scope.launch { domain.openSupportRequest(orderId, topic, message, "gui") } },
                onPay = { openPayment(orderId) },
            )
            return
        }
    }

    selectedReviewSku?.let { sku ->
        val product = products.firstOrNull { it.sku == sku }
        if (product == null) {
            selectedReviewSku = null
        } else {
            ProductReviewsScreen(
                product = product,
                reviews = reviews.filter { it.sku == sku },
                onBack = { selectedReviewSku = null },
            )
            return
        }
    }

    selectedProductId?.let { productId ->
            ProductDetailScreen(
                variants = products.filter { it.product_id.ifBlank { it.sku } == productId },
                reviews = reviews,
                deliveryOptions = deliveryOptions,
            selectedSku = selectedProductSku,
            onPriceAlerts = { sku ->
                priceAlertSpec = org.json.JSONObject().put("offer_id", sku).put("quantity", 1).put("guests", 1)
                priceAlertsOpen = true
            },
            isSaved = savedProducts.any { it.product_id == productId },
            onBack = {
                selectedProductId = null
                selectedProductSku = null
                if (productDetailFromSaved) { savedProductsOpen = true; productDetailFromSaved = false }
            },
            onSelectVariant = { sku -> selectedProductSku = sku },
            onOpenReviews = { sku -> selectedReviewSku = sku },
            onAdd = { sku, quantity ->
                domain.addToCart(sku, quantity, "gui").accepted
            },
            quantitiesInCart = cart.associate { it.sku to it.quantity },
            onCart = { selectedProductId = null; selectedProductSku = null; tab = ShoppingTab.CART },
            onToggleSaved = { changeFavorite(productId, savedProducts.any { it.product_id == productId }) },
        )
        return
    }

    Scaffold(
        modifier = Modifier.semantics { testTagsAsResourceId = true },
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                ShoppingTab.entries.forEach { item ->
                NavigationBarItem(
                    selected = tab == item,
                        onClick = { tab = item; checkoutStage = null },
                        modifier = Modifier.testTag("nav_${item.name.lowercase()}"),
                        icon = {
                            val icon = when (item) {
                                ShoppingTab.SHOP -> Icons.Default.Storefront
                                ShoppingTab.CART -> Icons.Default.ShoppingCart
                                ShoppingTab.ORDERS -> Icons.Default.ReceiptLong
                                ShoppingTab.ACCOUNT -> Icons.Default.Person
                            }
                            if (item == ShoppingTab.CART && cart.isNotEmpty()) {
                                BadgedBox(badge = { Badge { Text(cart.sumOf { it.quantity }.toString()) } }) {
                                    Icon(icon, contentDescription = item.label)
                                }
                            } else {
                                Icon(icon, contentDescription = item.label)
                            }
                        },
                        label = { Text(item.label) },
                    )
                }
            }
        },
    ) { padding ->
        if (shopAddressPickerOpen) {
            AddressSelectionScreen(
                addresses = addresses,
                onBack = { shopAddressPickerOpen = false },
                onSelect = { addressId ->
                    scope.launch {
                        domain.selectAddress(addressId, "gui")
                        shopAddressPickerOpen = false
                    }
                },
                modifier = Modifier.padding(padding),
            )
        } else if (checkoutStage != null && tab == ShoppingTab.CART && cart.isNotEmpty()) {
            when (checkoutStage) {
                CheckoutStage.ADDRESS -> AddressSelectionScreen(
                    addresses = addresses,
                    onBack = { checkoutStage = CheckoutStage.REVIEW },
                    onSelect = { addressId ->
                        scope.launch {
                            domain.selectAddress(addressId, "gui")
                            checkoutStage = CheckoutStage.REVIEW
                        }
                    },
                    modifier = Modifier.padding(padding),
                )
                CheckoutStage.DELIVERY -> DeliveryOptionScreen(
                    options = deliveryOptions,
                    onBack = { checkoutStage = CheckoutStage.REVIEW },
                    onSelect = { optionId ->
                        scope.launch {
                            domain.selectDeliveryOption(optionId, "gui")
                            checkoutStage = CheckoutStage.REVIEW
                        }
                    },
                    modifier = Modifier.padding(padding),
                )
                else -> CheckoutReviewScreen(
                    products = products.associateBy { it.sku },
                    cart = cart,
                    selectedAddress = addresses.firstOrNull { it.is_selected },
                    selectedDelivery = deliveryOptions.firstOrNull { it.is_selected && it.available },
                    onChangeAddress = { checkoutStage = CheckoutStage.ADDRESS },
                    onChangeDelivery = { checkoutStage = CheckoutStage.DELIVERY },
                    onBack = { checkoutStage = null },
                    onContinue = {
                        scope.launch {
                            checkoutError = null
                            val orderId = domain.beginPaymentCheckout("gui")
                            if (orderId != null) {
                                checkoutStage = null
                                tab = ShoppingTab.ORDERS
                                openPayment(orderId)
                            } else {
                                checkoutError = "Checkout could not be created. Review current prices, stock, delivery and address, then try again."
                            }
                        }
                    },
                    modifier = Modifier.padding(padding),
                )
            }
        } else when (tab) {
            ShoppingTab.SHOP -> ProductList(
                products = products,
                reviews = reviews,
                preference = searchPreference,
                selectedAddress = addresses.firstOrNull { it.is_selected },
                onPreference = { preference ->
                    scope.launch { CommandReceiver.persistSearchPreference(database, preference, "gui") }
                },
                onChangeAddress = { shopAddressPickerOpen = true },
                onAdd = { sku -> scope.launch { domain.addToCart(sku, 1, "gui") } },
                onOpen = { product ->
                    selectedProductId = product.product_id.ifBlank { product.sku }
                    selectedProductSku = product.sku
                },
                modifier = Modifier.padding(padding),
            )

            ShoppingTab.CART -> CartScreen(
                products = products.associateBy { it.sku },
                cart = cart,
                selectedDelivery = deliveryOptions.firstOrNull { it.is_selected && it.available },
                onCheckout = { checkoutStage = CheckoutStage.REVIEW },
                onIncrease = { sku, quantity -> scope.launch { domain.setCartQuantity(sku, quantity + 1, "gui") } },
                onDecrease = { sku, quantity -> scope.launch { domain.setCartQuantity(sku, quantity - 1, "gui") } },
                onRemove = { sku -> scope.launch { domain.removeFromCart(sku, "gui") } },
                onAcceptChanges = { scope.launch { domain.acceptCartChanges("gui") } },
                modifier = Modifier.padding(padding),
            )

            ShoppingTab.ORDERS -> OrderScreen(
                orders = orders,
                onOpen = { selectedOrderId = it },
                onCancel = { id -> scope.launch { domain.cancelOrder(id, "gui") } },
                onPay = openPayment,
                modifier = Modifier.padding(padding),
            )

            ShoppingTab.ACCOUNT -> ShoppingAccountScreen(
                products = products,
                saved = savedProducts,
                onSaved = { savedProductsOpen = true },
                onManageAlerts = { priceAlertSpec = null; priceAlertsOpen = true },
                onOrders = { tab = ShoppingTab.ORDERS },
                onPriceAlert = { product ->
                    priceAlertSpec = org.json.JSONObject().put("offer_id", product.sku).put("quantity", 1).put("guests", 1)
                    priceAlertsOpen = true
                },
                orders = orders,
                cartCount = cart.sumOf { it.quantity },
                selectedAddress = addresses.firstOrNull { it.is_selected },
                onOpenProduct = { productId ->
                    selectedProductId = productId
                    selectedProductSku = products.firstOrNull {
                        it.product_id.ifBlank { it.sku } == productId
                    }?.sku
                },
                onBrowse = { tab = ShoppingTab.SHOP },
                onChangeAddress = { shopAddressPickerOpen = true },
                modifier = Modifier.padding(padding),
            )
        }
    }
}

@Composable
private fun CheckoutReviewScreen(
    products: Map<String, Product>,
    cart: List<CartItem>,
    selectedAddress: ShoppingAddress?,
    selectedDelivery: DeliveryOption?,
    onChangeAddress: () -> Unit,
    onChangeDelivery: () -> Unit,
    onBack: () -> Unit,
    onContinue: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = onBack)
    val itemTotal = cart.sumOf { it.quantity * it.unit_price_minor }
    val total = itemTotal + (selectedDelivery?.fee_minor ?: 0L)
    val currencies = cart.mapNotNull { products[it.sku]?.currency }
    val currencyConflict = com.dynamicworld.shopping.domain.shoppingCurrencyConflict(currencies)
    val currency = currencies.distinct().singleOrNull()
    val conflicts = cart.mapNotNull { item ->
        val product = products[item.sku]
        when {
            product == null -> "${item.sku} is no longer listed"
            !product.available || product.stock_count < item.quantity -> "${product.title} has less stock than requested"
            product.price_minor != item.unit_price_minor -> "${product.title} price changed to ${money(product.price_minor, product.currency)}"
            product.resource_version != item.observed_resource_version -> "${product.title} listing changed; review it"
            else -> null
        }
    } + listOfNotNull(currencyConflict)
    LazyColumn(
        modifier = modifier.fillMaxSize().testTag("checkout_review"),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            WorldAppHeader(
                eyebrow = "Secure checkout",
                title = "Review your order",
                subtitle = "Check delivery and total before authorizing payment.",
            )
        }
        items(cart, key = { it.sku }) { item ->
            val product = products[item.sku]
            WorldSurfaceCard(Modifier.fillMaxWidth()) {
                Row(
                    Modifier.fillMaxWidth().padding(16.dp),
                    horizontalArrangement = Arrangement.spacedBy(13.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (product != null) {
                        ProductArtwork(product, 0, Modifier.size(width = 72.dp, height = 82.dp))
                    }
                    Column(Modifier.weight(1f)) {
                        Text(product?.title ?: item.sku, style = MaterialTheme.typography.titleMedium)
                        Text(
                            "${product?.variant_label?.takeIf { it.isNotBlank() } ?: "Standard"} · Qty ${item.quantity}",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        product?.let {
                            Text(deliveryPromise(it), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                        }
                    }
                    Text(money(item.unit_price_minor * item.quantity, products[item.sku]?.currency ?: "USD"), style = MaterialTheme.typography.titleMedium)
                }
            }
        }
        item {
            WorldSurfaceCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(18.dp)) {
                    WorldSectionHeader("Delivery and payment")
                    Spacer(Modifier.height(12.dp))
                    CheckoutSelectionRow(
                        icon = Icons.Default.Home,
                        title = selectedAddress?.let { "Deliver to ${it.label}" } ?: "Select a delivery address",
                        detail = selectedAddress?.let { "${it.line1} · ${it.city_region} ${it.postal_code}" }
                            ?: "A validated address is required before payment",
                        actionLabel = "Change",
                        onClick = onChangeAddress,
                        tag = "btn_change_checkout_address",
                    )
                    Spacer(Modifier.height(12.dp))
                    CheckoutSelectionRow(
                        icon = Icons.Default.LocalShipping,
                        title = selectedDelivery?.label ?: "Select delivery",
                        detail = selectedDelivery?.let { "${if (it.fee_minor == 0L) "FREE" else money(it.fee_minor)} · ${it.description}" }
                            ?: "Choose an available delivery option",
                        actionLabel = "Change",
                        onClick = onChangeDelivery,
                        tag = "btn_change_delivery_option",
                    )
                    Spacer(Modifier.height(12.dp))
                    CheckoutDetailRow(Icons.Default.Security, "Payment", "Choose and confirm securely in Payments")
                    Spacer(Modifier.height(16.dp))
                    Divider()
                    Spacer(Modifier.height(12.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Items", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text((currency?.let { money(itemTotal, it) } ?: "Multiple currencies"))
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Delivery", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(selectedDelivery?.fee_minor?.let { money(it) } ?: "—")
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Order total", style = MaterialTheme.typography.titleMedium)
                        Text(if (currencyConflict == null) money(total) else "Unavailable", style = MaterialTheme.typography.titleLarge)
                    }
                    Text("Taxes included where applicable", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        if (conflicts.isNotEmpty()) {
            item {
                WorldSurfaceCard(Modifier.fillMaxWidth().testTag("checkout_review_conflict")) {
                    Column(Modifier.padding(16.dp)) {
                        Text(if (currencyConflict == null) "Cart changed while you were reviewing" else "Checkout unavailable", style = MaterialTheme.typography.titleMedium)
                        conflicts.forEach { Text(it, color = MaterialTheme.colorScheme.error) }
                        Text(if (currencyConflict == null) "Go back to cart to accept the latest price and stock." else "Remove unsupported items before continuing.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(onClick = onBack, modifier = Modifier.weight(1f).testTag("btn_back_to_cart")) {
                    Text("Back to cart")
                }
                Button(
                    onClick = onContinue,
                    enabled = conflicts.isEmpty() && selectedAddress?.is_validated == true && selectedDelivery != null,
                    modifier = Modifier.weight(1f).testTag("btn_continue_payment"),
                ) { Text("Pay ${(currency?.let { money(total, it) } ?: "Multiple currencies")}") }
            }
        }
    }
}

@Composable
private fun CheckoutSelectionRow(
    icon: ImageVector,
    title: String,
    detail: String,
    actionLabel: String,
    onClick: () -> Unit,
    tag: String,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer) {
            Icon(icon, contentDescription = null, modifier = Modifier.padding(9.dp).size(19.dp), tint = MaterialTheme.colorScheme.primary)
        }
        Spacer(Modifier.width(11.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.labelLarge)
            Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        TextButton(onClick = onClick, modifier = Modifier.testTag(tag)) { Text(actionLabel) }
    }
}

@Composable
private fun AddressSelectionScreen(
    addresses: List<ShoppingAddress>,
    onBack: () -> Unit,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = onBack)
    LazyColumn(
        modifier = modifier.fillMaxSize().testTag("screen_checkout_address_picker"),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack, modifier = Modifier.testTag("btn_address_picker_back")) {
                    Icon(Icons.Default.ArrowBack, contentDescription = "Back to checkout")
                }
                Column {
                    Text("Delivery address", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                    Text("Choose a validated saved address", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        if (addresses.isEmpty()) {
            item { WorldEmptyState(title = "No saved address", body = "Add a valid delivery address before continuing.", symbol = "⌂") }
        } else items(addresses, key = ShoppingAddress::address_id) { address ->
            WorldSurfaceCard(
                modifier = Modifier.fillMaxWidth().testTag("checkout_address_${address.address_id}"),
                onClick = if (address.is_validated) ({ onSelect(address.address_id) }) else null,
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(address.label, style = MaterialTheme.typography.titleMedium)
                        WorldStatusPill(
                            if (address.is_selected) "Selected" else if (address.is_validated) "Validated" else "Needs review",
                            if (address.is_validated) WorldStatusTone.SUCCESS else WorldStatusTone.CRITICAL,
                        )
                    }
                    Text(address.recipient, fontWeight = FontWeight.SemiBold)
                    Text("${address.line1}\n${address.city_region} ${address.postal_code}", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (address.delivery_instructions.isNotBlank()) Text(address.delivery_instructions, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
private fun DeliveryOptionScreen(
    options: List<DeliveryOption>,
    onBack: () -> Unit,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = onBack)
    LazyColumn(
        modifier = modifier.fillMaxSize().testTag("screen_delivery_option_picker"),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack, modifier = Modifier.testTag("btn_delivery_picker_back")) {
                    Icon(Icons.Default.ArrowBack, contentDescription = "Back to checkout")
                }
                Column {
                    Text("Delivery speed", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                    Text("The selected fee is included in the payment total", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        items(options, key = DeliveryOption::option_id) { option ->
            WorldSurfaceCard(
                modifier = Modifier.fillMaxWidth().testTag("delivery_option_${option.option_id}"),
                onClick = if (option.available) ({ onSelect(option.option_id) }) else null,
            ) {
                Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.LocalShipping, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(option.label, style = MaterialTheme.typography.titleMedium)
                        Text(option.description, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("Usually ${option.eta_days} days", style = MaterialTheme.typography.labelMedium)
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Text(if (option.fee_minor == 0L) "FREE" else money(option.fee_minor), fontWeight = FontWeight.Bold)
                        if (option.is_selected) Text("Selected", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
    }
}

@Composable
private fun CheckoutDetailRow(icon: ImageVector, title: String, detail: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer) {
            Icon(icon, contentDescription = null, modifier = Modifier.padding(9.dp).size(19.dp), tint = MaterialTheme.colorScheme.primary)
        }
        Spacer(Modifier.width(11.dp))
        Column {
            Text(title, style = MaterialTheme.typography.labelLarge)
            Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun ProductList(
    products: List<Product>,
    reviews: List<ProductReview>,
    preference: SearchPreference,
    selectedAddress: ShoppingAddress?,
    onPreference: (SearchPreference) -> Unit,
    onChangeAddress: () -> Unit,
    onAdd: (String) -> Unit,
    onOpen: (Product) -> Unit,
    modifier: Modifier = Modifier,
) {
    var queryDraft by remember(preference.query) { mutableStateOf(preference.query) }
    val keyboard = LocalSoftwareKeyboardController.current
    val query = preference.query.trim()
    val selectedCategory = preference.category
    val availabilityFilter = preference.availability_filter
    val sortMode = preference.sort_mode
    val categories = listOf("All") + products.map { it.category }.filter { it.isNotBlank() }.distinct().sorted()
    fun search() {
        onPreference(preference.copy(query = queryDraft.trim(), category = "All", results_open = true))
        keyboard?.hide()
    }
    fun home() { onPreference(SearchPreference()); queryDraft = ""; keyboard?.hide() }
    BackHandler(enabled = preference.results_open) { home() }
    val filtered = products.filter {
        (selectedCategory == "All" || it.category == selectedCategory) &&
            when (availabilityFilter) {
                "In stock" -> it.available && it.stock_count > 0
                "Fast delivery" -> it.available && it.stock_count > 0 && it.delivery_days <= 2
                "Under $25" -> it.currency == "USD" && it.price_minor < 2500
                else -> true
            } && it.matchesSearch(query)
    }.let { candidates ->
        when (sortMode) {
            "Price low" -> candidates.sortedBy(Product::price_minor)
            "Fastest" -> candidates.sortedWith(compareBy<Product> { it.delivery_days }.thenByDescending { it.rating })
            "Top rated" -> candidates.sortedByDescending(Product::rating)
            else -> if (query.isNotBlank()) candidates.sortedWith(productSearchOrder(query)) else {
                val categories = candidates.groupBy { it.category }.toSortedMap().values.toList()
                (0 until (categories.maxOfOrNull { it.size } ?: 0)).flatMap { index -> categories.mapNotNull { it.getOrNull(index) } }
            }
        }
    }
    val families = filtered.groupBy { it.product_id.ifBlank { it.sku } }.values.toList()
    Column(modifier.fillMaxSize().testTag(if (preference.results_open) "screen_shopping_search_results" else "shopping_catalog")) {
        Column(Modifier.background(Color.White).padding(horizontal = 14.dp, vertical = 10.dp)) {
            if (!preference.results_open) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Shopping", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.ExtraBold,
                        color = MaterialTheme.colorScheme.primary, modifier = Modifier.weight(1f))
                    TextButton(onClick = onChangeAddress) {
                        Icon(Icons.Default.LocationOn, null, Modifier.size(16.dp))
                        Text(selectedAddress?.label ?: "Delivery address", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (preference.results_open) IconButton(onClick = { home() }, modifier = Modifier.testTag("btn_search_results_back")) {
                    Icon(Icons.Default.ArrowBack, "Back to shopping home")
                }
                OutlinedTextField(
                    value = queryDraft, onValueChange = { queryDraft = it },
                    placeholder = { Text("Search products, brands & shops", style = MaterialTheme.typography.bodyMedium) },
                    leadingIcon = { Icon(Icons.Default.Search, null, Modifier.size(20.dp)) },
                    trailingIcon = {
                        Button(onClick = { search() }, shape = RoundedCornerShape(24.dp),
                            contentPadding = PaddingValues(horizontal = 14.dp),
                            modifier = Modifier.padding(end = 6.dp).height(38.dp).testTag("btn_open_search_results")) { Text("Search") }
                    },
                    singleLine = true, shape = RoundedCornerShape(28.dp),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { search() }),
                    modifier = Modifier.weight(1f).testTag("input_product_search"),
                )
            }
        }
        LazyColumn(contentPadding = PaddingValues(bottom = 20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                LazyRow(contentPadding = PaddingValues(horizontal = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(categories, key = { it }) { category ->
                        FilterChip(selected = selectedCategory == category,
                            onClick = { onPreference(preference.copy(category = category, results_open = true)) },
                            label = { Text(category) },
                            modifier = Modifier.testTag("filter_category_${category.lowercase().replace(' ', '_')}"))
                    }
                }
            }
            if (!preference.results_open && products.isNotEmpty()) item {
                Row(Modifier.padding(horizontal = 14.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    DiscoveryTile("Everyday finds", "Explore under $25", Icons.Default.ShoppingCart, Modifier.weight(1f)) {
                        onPreference(SearchPreference(availability_filter = "Under $25", results_open = true))
                    }
                    DiscoveryTile("Ready to go", "Arrives in 1–2 days", Icons.Default.LocalShipping, Modifier.weight(1f)) {
                        onPreference(SearchPreference(availability_filter = "Fast delivery", results_open = true))
                    }
                }
            }
            if (preference.results_open) item {
                LazyRow(contentPadding = PaddingValues(horizontal = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(listOf("Any", "In stock", "Fast delivery", "Under $25")) { filter ->
                        FilterChip(selected = availabilityFilter == filter,
                            onClick = { onPreference(preference.copy(availability_filter = filter)) },
                            label = { Text(filter) },
                            modifier = Modifier.testTag("filter_availability_${filter.lowercase().replace(' ', '_').replace('$', 's')}"))
                    }
                }
            }
            item {
                Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(if (preference.results_open) "${families.size} products" else "Discover something good",
                        style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    TextButton(onClick = {
                        onPreference(preference.copy(sort_mode = when (sortMode) {
                            "Recommended" -> "Price low"; "Price low" -> "Fastest"; "Fastest" -> "Top rated"; else -> "Recommended"
                        }, results_open = true))
                    }, modifier = Modifier.testTag("btn_cycle_product_sort")) { Text("$sortMode ↕", style = MaterialTheme.typography.labelMedium) }
                }
            }
            if (families.isEmpty()) item {
                WorldEmptyState(modifier = Modifier.padding(20.dp), symbol = "⌕",
                    title = if (products.isEmpty()) "No products yet" else "No matching products",
                    body = "Try another product, brand or category.", actionLabel = "Clear filters", onAction = { home() })
            }
            itemsIndexed(families.chunked(2), key = { index, row -> "$index-${row.first().first().sku}" }) { rowIndex, row ->
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.Top) {
                    row.forEachIndexed { columnIndex, family ->
                        ProductFamilyCard(family, rowIndex * 2 + columnIndex, reviews, onAdd, onOpen, Modifier.weight(1f),
                            relatedMatch = query.isNotBlank() && family.none { it.matchesAllSearchTerms(query) })
                    }
                    if (row.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun DiscoveryTile(title: String, subtitle: String, icon: ImageVector, modifier: Modifier, onClick: () -> Unit) {
    Surface(modifier.clickable(onClick = onClick), shape = RoundedCornerShape(16.dp), color = Color(0xFFFFEEDD)) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Icon(icon, null, Modifier.size(25.dp), tint = Color(0xFFDA4B0B))
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
            Text(subtitle, style = MaterialTheme.typography.labelSmall, color = Color(0xFF925E40))
        }
    }
}

@Composable
private fun AccountAction(icon: ImageVector, title: String, subtitle: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
            Text(title, fontWeight = FontWeight.SemiBold)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Icon(Icons.Default.KeyboardArrowRight, null)
    }
}

@Composable
private fun ProductFamilyCard(
    variants: List<Product>,
    index: Int,
    reviews: List<ProductReview>,
    onAdd: (String) -> Unit,
    onOpen: (Product) -> Unit,
    modifier: Modifier = Modifier,
    relatedMatch: Boolean = false,
) {
    val product = variants.first()
    Surface(modifier.clickable { onOpen(product) }.testTag("product_row_${product.sku}"),
        shape = RoundedCornerShape(14.dp), color = Color.White) {
        Column {
            Box {
                ProductArtwork(product, index, Modifier.fillMaxWidth().aspectRatio(1f))
                if (!product.available || product.stock_count <= 0) {
                    Surface(Modifier.align(Alignment.BottomEnd).padding(8.dp), shape = RoundedCornerShape(6.dp), color = Color(0xFF555555)) {
                        Text("Sold out", color = Color.White, modifier = Modifier.padding(6.dp), style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
            Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                if (relatedMatch) Text("Related match", style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(product.title, style = MaterialTheme.typography.bodyMedium, maxLines = 2, minLines = 2,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("open_product_${product.sku}"))
                Text(product.seller, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(money(product.price_minor, product.currency), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                    if (variants.size > 1) Text("${variants.size} options", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text(deliveryPromise(product), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun ProductTrustLine(product: Product, reviewCount: Int) {
    if (reviewCount == 0) {
        Text(
            "New listing · no reviews yet",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.testTag("product_review_count_${product.sku}"),
        )
    } else {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("★ ${"%.1f".format(product.rating)}", style = MaterialTheme.typography.labelMedium, color = Color(0xFF8A5700), fontWeight = FontWeight.Bold)
            Text("  $reviewCount", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun ProductDetailScreen(
    variants: List<Product>,
    reviews: List<ProductReview>,
    deliveryOptions: List<DeliveryOption>,
    selectedSku: String?,
    onPriceAlerts: (String) -> Unit = {},
    isSaved: Boolean,
    onBack: () -> Unit,
    onSelectVariant: (String) -> Unit,
    onOpenReviews: (String) -> Unit,
    onAdd: suspend (String, Int) -> Boolean,
    quantitiesInCart: Map<String, Int>,
    onToggleSaved: () -> Unit,
    onCart: () -> Unit,
) {
    if (variants.isEmpty()) {
        BackHandler(onBack = onBack)
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("This product is no longer available")
        }
        return
    }
    val product = variants.firstOrNull { it.sku == selectedSku } ?: variants.first()
    var selectingOptions by remember { mutableStateOf(false) }
    val snackbar = remember { SnackbarHostState() }
    val detailScope = rememberCoroutineScope()
    BackHandler(enabled = !selectingOptions) { onBack() }
    if (selectingOptions) {
        CartOptionsSheet(variants, product.sku, quantitiesInCart,
            onDismiss = { selectingOptions = false },
            onConfirm = { sku, quantity ->
                val added = onAdd(sku, quantity)
                if (added) {
                    onSelectVariant(sku)
                    selectingOptions = false
                    detailScope.launch {
                        if (snackbar.showSnackbar("Added to cart", actionLabel = "View cart", withDismissAction = true,
                                duration = SnackbarDuration.Long) == SnackbarResult.ActionPerformed) onCart()
                    }
                }
                added
            })
    }
    val productReviews = reviews.filter { it.sku == product.sku }
    Scaffold(
        modifier = Modifier
            .testTag("screen_product_detail_${product.product_id}")
            .semantics { testTagsAsResourceId = true },
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(snackbar, Modifier.testTag("cart_feedback")) },
        topBar = {
            Surface(color = MaterialTheme.colorScheme.surface, shadowElevation = 1.dp) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = onBack, modifier = Modifier.testTag("btn_product_detail_back")) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "Back")
                    }
                    Text("Product details", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                    IconButton(onClick = onCart, modifier = Modifier.testTag("detail_open_cart")) {
                        Icon(Icons.Default.ShoppingCart, "Open cart")
                    }
                }
            }
        },
        bottomBar = {
            Surface(color = MaterialTheme.colorScheme.surface, shadowElevation = 10.dp) {
                Row(
                    Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.clickable(onClick = onToggleSaved).padding(horizontal = 14.dp).testTag("btn_save_product"), horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(if (isSaved) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                            if (isSaved) "Remove from saved" else "Save product", tint = MaterialTheme.colorScheme.primary)
                        Text(if (isSaved) "Saved" else "Save", style = MaterialTheme.typography.labelSmall)
                    }
                    Button(
                        onClick = { selectingOptions = true },
                        enabled = variants.any { it.available && it.stock_count > 0 },
                        modifier = Modifier.weight(1.25f).height(52.dp).testTag("detail_add_to_cart_${product.sku}"),
                    ) { Text(if (variants.any { it.available && it.stock_count > 0 }) "Add to cart" else "Unavailable") }
                }
            }
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(bottom = 20.dp),
        ) {
            item {
                ProductArtwork(
                    product = product,
                    index = variants.indexOf(product),
                    modifier = Modifier.fillMaxWidth().height(270.dp),
                )
            }
            item {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(money(product.price_minor, product.currency), style = MaterialTheme.typography.headlineLarge,
                            fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary, modifier = Modifier.weight(1f))
                        TextButton(onClick = { onPriceAlerts(product.sku) }, modifier = Modifier.testTag("detail_price_alert")) {
                            Icon(Icons.Default.NotificationsNone, null, Modifier.size(18.dp))
                            Text("Price drop alert", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                    Text(product.title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    if (productReviews.isEmpty()) {
                        Text(
                            "New listing · no reviews yet",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.testTag("product_review_count"),
                        )
                    } else {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("★ ${"%.1f".format(product.rating)}", color = Color(0xFF8A5700), fontWeight = FontWeight.Bold)
                            Text("  ${productReviews.size} reviews", color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("product_review_count"))
                        }
                    }
                    WorldStatusPill(
                        when {
                            !product.available || product.stock_count <= 0 -> "Out of stock"
                            product.stock_count <= 3 -> "Only ${product.stock_count} left"
                            else -> "In stock"
                        },
                        when {
                            !product.available || product.stock_count <= 0 -> WorldStatusTone.CRITICAL
                            product.stock_count <= 3 -> WorldStatusTone.WARNING
                            else -> WorldStatusTone.SUCCESS
                        },
                    )
                }
            }
            if (variants.size > 1) {
                item {
                    Column(Modifier.padding(horizontal = 20.dp, vertical = 4.dp)) {
                        Text("Choose an option", style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.height(8.dp))
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            variants.forEach { variant ->
                                FilterChip(
                                    selected = variant.sku == product.sku,
                                    onClick = { onSelectVariant(variant.sku) },
                                    label = { Text(variant.variant_label.ifBlank { variant.title }) },
                                    modifier = Modifier.testTag("detail_variant_${variant.sku}"),
                                )
                            }
                        }
                    }
                }
            }
            item {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Divider()
                    CheckoutDetailRow(Icons.Default.LocalShipping, deliveryPromise(product),
                        productDeliveryFee(deliveryOptions, product.currency))
                    CheckoutDetailRow(Icons.Default.Security, "Secure purchase", "Protected payment and easy returns")
                    Divider()
                    Text("About this item", style = MaterialTheme.typography.titleLarge)
                    Text(product.description, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(
                        "Sold and fulfilled by ${product.seller}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (productReviews.isNotEmpty()) {
                        OutlinedButton(
                            onClick = { onOpenReviews(product.sku) },
                            modifier = Modifier.fillMaxWidth().testTag("btn_product_reviews"),
                        ) { Text("Read ${productReviews.size} verified review${if (productReviews.size == 1) "" else "s"}") }
                        productReviews.take(3).forEach { review ->
                            WorldSurfaceCard(Modifier.fillMaxWidth().testTag("product_review_${review.review_id}")) {
                                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text("${"★".repeat(review.rating)}  ${review.title}", fontWeight = FontWeight.SemiBold)
                                        if (review.verified_purchase) Text("Verified purchase", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                                    }
                                    Text(review.body)
                                    Text("${review.author_label} · ${review.helpful_count} found helpful${if (review.media_type == "photo") " · customer photo" else ""}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
private fun CartOptionsSheet(
    variants: List<Product>, initialSku: String, quantitiesInCart: Map<String, Int>,
    onDismiss: () -> Unit, onConfirm: suspend (String, Int) -> Boolean,
) {
    var sku by remember { mutableStateOf(initialSku) }
    var quantity by remember { mutableStateOf(1) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    com.dynamicworld.designsystem.WorldErrorDialog(error, "Item not added")
    val scope = rememberCoroutineScope()
    val product = variants.firstOrNull { it.sku == sku }
    val remaining = if (product?.available == true) (product.stock_count - (quantitiesInCart[sku] ?: 0)).coerceAtLeast(0) else 0
    ModalBottomSheet(onDismissRequest = { if (!busy) onDismiss() },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = Color.White) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).navigationBarsPadding()
            .padding(bottom = 20.dp).semantics { testTagsAsResourceId = true }.testTag("cart_options_sheet"), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Choose your options", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                TextButton(onClick = onDismiss, enabled = !busy) { Text("Cancel") }
            }
            if (product != null) Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                ProductArtwork(product, 0, Modifier.size(84.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(product.title, maxLines = 2, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
                    Text(money(product.price_minor, product.currency), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    Text(if (remaining > 0) "$remaining available to add" else "No more stock available",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Text(if (variants.size > 1) "Options" else "Selected item", style = MaterialTheme.typography.titleSmall)
            variants.forEach { option ->
                val available = option.available && option.stock_count > (quantitiesInCart[option.sku] ?: 0)
                FilterChip(selected = sku == option.sku, enabled = !busy,
                    onClick = { sku = option.sku; quantity = 1; error = null },
                    label = { Text(listOf(option.variant_label.ifBlank { "Standard" }, option.seller,
                        if (available) money(option.price_minor, option.currency) else "Sold out").joinToString(" · ")) },
                    modifier = Modifier.fillMaxWidth().testTag("cart_option_${option.sku}"))
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Quantity", modifier = Modifier.weight(1f), fontWeight = FontWeight.Medium)
                IconButton(onClick = { quantity-- }, enabled = !busy && quantity > 1, modifier = Modifier.testTag("cart_quantity_decrease")) {
                    Icon(Icons.Default.Remove, "Decrease quantity")
                }
                Text(quantity.toString(), modifier = Modifier.testTag("cart_quantity_value"), fontWeight = FontWeight.Bold)
                IconButton(onClick = { quantity++ }, enabled = !busy && quantity < minOf(remaining, 99), modifier = Modifier.testTag("cart_quantity_increase")) {
                    Icon(Icons.Default.Add, "Increase quantity")
                }
            }
            if (product != null) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Item subtotal")
                Text(money(product.price_minor * quantity, product.currency), fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("cart_add_error")) }
            Button(onClick = submit@ {
                if (busy) return@submit
                busy = true; error = null
                scope.launch {
                    try {
                        if (!onConfirm(sku, quantity)) error = "Stock changed. Review your selection and try again."
                    } catch (failure: Exception) {
                        if (failure is kotlinx.coroutines.CancellationException) throw failure
                        error = "Couldn't add to cart. Please try again."
                    } finally { busy = false }
                }
            }, enabled = !busy && product != null && quantity in 1..remaining,
                modifier = Modifier.fillMaxWidth().height(50.dp).testTag("confirm_add_to_cart")) {
                Text(if (busy) "Adding…" else "Confirm · Add to cart")
            }
        }
    }
}

@Composable
private fun ProductReviewsScreen(
    product: Product,
    reviews: List<ProductReview>,
    onBack: () -> Unit,
) {
    BackHandler(onBack = onBack)
    val average = reviews.map { it.rating }.average().takeIf { !it.isNaN() }
    val distribution = (5 downTo 1).associateWith { rating -> reviews.count { it.rating == rating } }
    Scaffold(
        modifier = Modifier
            .testTag("screen_product_reviews_${product.sku}")
            .semantics { testTagsAsResourceId = true },
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            Surface(color = MaterialTheme.colorScheme.surface, shadowElevation = 1.dp) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onBack, modifier = Modifier.testTag("btn_product_reviews_back")) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "Back")
                    }
                    Column(Modifier.weight(1f)) {
                        Text("Customer reviews", style = MaterialTheme.typography.titleLarge)
                        Text(product.title, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                WorldSurfaceCard(Modifier.fillMaxWidth().testTag("product_review_summary")) {
                    Row(Modifier.fillMaxWidth().padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.width(112.dp)) {
                            if (average == null) {
                                Text("New listing", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                                Text("No reviews yet", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            } else {
                                Text("%.1f".format(average), style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.Bold)
                                Text("★★★★★", color = Color(0xFF8A5700), style = MaterialTheme.typography.titleMedium)
                                Text("${reviews.size} reviews", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        Spacer(Modifier.width(18.dp))
                        Column(Modifier.weight(1f).testTag("product_review_distribution"), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            distribution.forEach { (rating, count) ->
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("$rating", style = MaterialTheme.typography.labelSmall, modifier = Modifier.width(14.dp))
                                    LinearProgressIndicator(
                                        progress = if (reviews.isEmpty()) 0f else count.toFloat() / reviews.size,
                                        modifier = Modifier.weight(1f).height(6.dp).clip(RoundedCornerShape(4.dp)),
                                        color = Color(0xFFB87816),
                                        trackColor = MaterialTheme.colorScheme.surfaceVariant,
                                    )
                                    Text("$count", style = MaterialTheme.typography.labelSmall, modifier = Modifier.width(24.dp).padding(start = 6.dp))
                                }
                            }
                        }
                    }
                }
            }
            item {
                Text("Reviews with photos and verified purchases", style = MaterialTheme.typography.titleMedium, modifier = Modifier.testTag("product_review_media"))
            }
            if (reviews.isEmpty()) {
                item { WorldEmptyState(title = "No reviews yet", body = "Reviews will appear after verified customers share their experience.", symbol = "★") }
            } else {
                items(reviews, key = ProductReview::review_id) { review ->
                    WorldSurfaceCard(Modifier.fillMaxWidth().testTag("product_review_detail_${review.review_id}")) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text("${"★".repeat(review.rating)}", color = Color(0xFF8A5700), fontWeight = FontWeight.Bold)
                                Text(DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(review.created_at)), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Text(review.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Text(review.body, style = MaterialTheme.typography.bodyLarge)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(review.author_label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                if (review.verified_purchase) WorldStatusPill("Verified purchase", WorldStatusTone.SUCCESS)
                                if (review.media_type == "photo") Text("▧ Customer photo", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                                Text("${review.helpful_count} helpful", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ShoppingAccountScreen(
    products: List<Product>,
    saved: List<SavedProduct>,
    onManageAlerts: () -> Unit,
    onSaved: () -> Unit,
    onOrders: () -> Unit,
    onPriceAlert: (Product) -> Unit,
    orders: List<ShoppingOrder>,
    cartCount: Int,
    selectedAddress: ShoppingAddress?,
    onOpenProduct: (String) -> Unit,
    onBrowse: () -> Unit,
    onChangeAddress: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val savedProducts = saved.mapNotNull { marker ->
        products.firstOrNull { it.product_id.ifBlank { it.sku } == marker.product_id }
    }
    LazyColumn(
        modifier = modifier.fillMaxSize().testTag("screen_shopping_account"),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Column(Modifier.fillMaxWidth().padding(bottom = 2.dp)) {
                Text("My account", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                Text("Your shopping, all in one place", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        item {
            Surface(shape = RoundedCornerShape(18.dp), color = Color.White) {
                Column(Modifier.padding(8.dp)) {
                    AccountAction(Icons.Default.FavoriteBorder, "My favorites", "${savedProducts.size} saved products · price reminders", onSaved)
                    Divider(Modifier.padding(horizontal = 12.dp), color = Color(0xFFF3F3F3))
                    AccountAction(Icons.Default.ReceiptLong, "My orders", "${orders.size} orders", onOrders)
                }
            }
        }
        item {
            Surface(
                modifier = Modifier.fillMaxWidth().clickable(onClick = onChangeAddress).testTag("account_delivery_address"),
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Default.LocationOn, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(11.dp))
                    Column(Modifier.weight(1f)) {
                        Text("Deliver to ${selectedAddress?.label ?: "Home"}", fontWeight = FontWeight.SemiBold)
                        Text(
                            selectedAddress?.let { "${it.line1} · ${it.city_region} ${it.postal_code}" }
                                ?: "Choose a validated delivery address",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                        )
                    }
                    Icon(Icons.Default.KeyboardArrowRight, contentDescription = "Change address")
                }
            }
        }
    }
}

@Composable
private fun ProductArtwork(product: Product, index: Int, modifier: Modifier = Modifier) {
    val icon = productIcon(product)
    val colors = productArtworkColors(product, index)
    val photoResource = productPhotoResource(product)
    val artworkDescription = productArtworkDescription(product, photoResource)
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(colors.first)
            .semantics { contentDescription = artworkDescription },
        contentAlignment = Alignment.Center,
    ) {
        if (photoResource != null) {
            Image(
                painter = painterResource(photoResource),
                contentDescription = productPhotoDescription(product),
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.06f)))
        } else {
            Box(
                modifier = Modifier.size(78.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.72f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, contentDescription = null, tint = colors.second, modifier = Modifier.size(46.dp))
            }
        }
        Surface(
            modifier = Modifier.align(Alignment.TopStart).padding(7.dp),
            shape = RoundedCornerShape(6.dp),
            color = Color.White.copy(alpha = 0.92f),
        ) {
            Text(
                ProductVisualPolicy.caption(product),
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
                style = MaterialTheme.typography.labelSmall,
                color = Color(0xFF374151),
            )
        }
        Surface(
            modifier = Modifier.align(Alignment.BottomStart).padding(9.dp),
            shape = RoundedCornerShape(8.dp),
            color = Color.White.copy(alpha = 0.92f),
        ) {
            Text(
                product.brand.take(12).uppercase(),
                modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp),
                style = MaterialTheme.typography.labelMedium,
                color = colors.second,
                maxLines = 1,
            )
        }
    }
}

/**
 * Code-native studio artwork for fictional charger SKUs. This is deliberately
 * product-shaped (body, prongs, ports, power tier), rather than a generic
 * category icon, so DynamicWorld can show several visually distinct fictional
 * listings without mislabelling a photographed real-world brand.
 */
@Composable
private fun ChargerProductArt(product: Product, accent: Color, modifier: Modifier = Modifier) {
    val searchable = "${product.title} ${product.description}".lowercase()
    val watts = Regex("(\\d{2,3})\\s*w").find(searchable)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 30
    val brandSeed = product.brand.fold(0) { sum, char -> sum + char.code }
    val darkBody = brandSeed.mod(3) == 1
    val body = if (darkBody) Color(0xFF26313A) else Color(0xFFF7F5F0)
    val bodyEdge = if (darkBody) Color(0xFF12191F) else Color(0xFFD5D9DC)
    val portCount = when {
        watts >= 65 && brandSeed.mod(2) == 0 -> 2
        else -> 1
    }
    Canvas(modifier) {
        drawCircle(
            brush = Brush.radialGradient(
                listOf(Color.White.copy(alpha = 0.8f), Color.Transparent),
                center = Offset(size.width * 0.52f, size.height * 0.44f),
                radius = size.minDimension * 0.55f,
            ),
            radius = size.minDimension * 0.55f,
            center = Offset(size.width * 0.52f, size.height * 0.44f),
        )
        val wide = watts >= 60
        val left = if (wide) size.width * 0.24f else size.width * 0.29f
        val top = if (wide) size.height * 0.20f else size.height * 0.17f
        val width = if (wide) size.width * 0.52f else size.width * 0.43f
        val height = if (wide) size.height * 0.55f else size.height * 0.58f
        val radius = size.minDimension * 0.08f

        // Soft tabletop shadow and offset side plane create a small studio-render feel.
        drawOval(
            color = Color.Black.copy(alpha = 0.16f),
            topLeft = Offset(left + size.width * 0.03f, top + height * 0.92f),
            size = Size(width * 0.98f, height * 0.22f),
        )
        drawRoundRect(
            color = bodyEdge,
            topLeft = Offset(left + size.width * 0.035f, top + size.height * 0.025f),
            size = Size(width, height),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(radius),
        )
        drawRoundRect(
            brush = Brush.linearGradient(
                colors = if (darkBody) {
                    listOf(Color(0xFF4A5965), body, Color(0xFF1D252C))
                } else {
                    listOf(Color.White, body, Color(0xFFE1E4E6))
                },
                start = Offset(left, top),
                end = Offset(left + width, top + height),
            ),
            topLeft = Offset(left, top),
            size = Size(width, height),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(radius),
        )

        // Foldable metal prongs.
        val prongColor = Color(0xFFB8BEC3)
        val prongWidth = size.width * 0.035f
        listOf(left + width * 0.34f, left + width * 0.66f).forEach { x ->
            drawRoundRect(
                brush = Brush.linearGradient(listOf(Color(0xFFE4E7E9), prongColor, Color(0xFF8D969C))),
                topLeft = Offset(x - prongWidth / 2f, top - height * 0.21f),
                size = Size(prongWidth, height * 0.24f),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(prongWidth / 2f),
            )
        }

        // USB-C / USB-A ports live on the front face and vary by power tier.
        val portWidth = width * if (portCount == 1) 0.30f else 0.24f
        val gap = width * 0.08f
        val total = portCount * portWidth + (portCount - 1) * gap
        repeat(portCount) { index ->
            val x = left + (width - total) / 2f + index * (portWidth + gap)
            drawRoundRect(
                color = Color(0xFF12171B),
                topLeft = Offset(x, top + height * 0.73f),
                size = Size(portWidth, height * 0.07f),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(height * 0.035f),
            )
            drawRoundRect(
                color = if (index == 0) accent.copy(alpha = 0.8f) else Color(0xFF7AA6C2),
                topLeft = Offset(x + portWidth * 0.18f, top + height * 0.752f),
                size = Size(portWidth * 0.64f, height * 0.022f),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(height * 0.011f),
            )
        }

        // A restrained power-tier mark differentiates 45W/65W worlds without fake branding.
        val bars = when { watts >= 65 -> 3; watts >= 45 -> 2; else -> 1 }
        repeat(bars) { index ->
            drawRoundRect(
                color = accent.copy(alpha = 0.85f),
                topLeft = Offset(left + width * 0.20f, top + height * (0.30f + index * 0.075f)),
                size = Size(width * (0.23f + index * 0.08f), height * 0.035f),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(height * 0.018f),
            )
        }
    }
}

@Composable
private fun PowerBankProductArt(product: Product, accent: Color, modifier: Modifier = Modifier) {
    val seed = product.sku.fold(0) { sum, char -> sum + char.code }
    val body = if (seed.mod(2) == 0) Color(0xFF1E2933) else Color(0xFFF2F0EA)
    val edge = if (seed.mod(2) == 0) Color(0xFF0F151A) else Color(0xFFCBD0D3)
    Canvas(modifier) {
        drawCircle(
            brush = Brush.radialGradient(listOf(Color.White.copy(alpha = 0.82f), Color.Transparent)),
            radius = size.minDimension * 0.52f,
            center = Offset(size.width * 0.5f, size.height * 0.43f),
        )
        val left = size.width * 0.20f
        val top = size.height * 0.24f
        val width = size.width * 0.60f
        val height = size.height * 0.43f
        drawOval(
            color = Color.Black.copy(alpha = 0.16f),
            topLeft = Offset(left + size.width * 0.03f, top + height * 0.88f),
            size = Size(width, height * 0.28f),
        )
        drawRoundRect(
            color = edge,
            topLeft = Offset(left + size.width * 0.025f, top + size.height * 0.022f),
            size = Size(width, height),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(size.minDimension * 0.08f),
        )
        drawRoundRect(
            brush = Brush.linearGradient(listOf(body.copy(alpha = 0.82f), body, edge)),
            topLeft = Offset(left, top),
            size = Size(width, height),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(size.minDimension * 0.08f),
        )
        repeat(4) { index ->
            drawCircle(
                color = if (index < 3) accent else Color(0xFF9BA3A8),
                radius = size.minDimension * 0.014f,
                center = Offset(left + width * (0.30f + index * 0.13f), top + height * 0.22f),
            )
        }
        drawRoundRect(
            color = Color(0xFF101519),
            topLeft = Offset(left + width * 0.33f, top + height * 0.72f),
            size = Size(width * 0.34f, height * 0.08f),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(height * 0.04f),
        )
        drawRoundRect(
            color = accent.copy(alpha = 0.65f),
            topLeft = Offset(left + width * 0.18f, top + height * 0.42f),
            size = Size(width * 0.46f, height * 0.055f),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(height * 0.028f),
        )
    }
}

@Composable
private fun TravelAdapterArt(product: Product, color: Color, modifier: Modifier = Modifier) {
    val euOnly = product.title.contains("EU", ignoreCase = true)
    Canvas(modifier) {
        val bodyLeft = size.width * 0.18f
        val bodyTop = size.height * 0.22f
        val bodyWidth = size.width * 0.64f
        val bodyHeight = size.height * 0.58f
        drawRoundRect(
            color = color,
            topLeft = Offset(bodyLeft, bodyTop),
            size = Size(bodyWidth, bodyHeight),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(size.width * 0.09f),
        )
        drawRoundRect(
            color = Color.White.copy(alpha = 0.92f),
            topLeft = Offset(size.width * 0.29f, size.height * 0.36f),
            size = Size(size.width * 0.42f, size.height * 0.23f),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(size.width * 0.035f),
        )
        if (euOnly) {
            drawCircle(color, radius = size.width * 0.035f, center = Offset(size.width * 0.43f, size.height * 0.475f))
            drawCircle(color, radius = size.width * 0.035f, center = Offset(size.width * 0.57f, size.height * 0.475f))
            drawLine(color, Offset(size.width * 0.36f, bodyTop), Offset(size.width * 0.36f, size.height * 0.08f), strokeWidth = size.width * 0.055f)
            drawLine(color, Offset(size.width * 0.64f, bodyTop), Offset(size.width * 0.64f, size.height * 0.08f), strokeWidth = size.width * 0.055f)
        } else {
            drawLine(color, Offset(size.width * 0.50f, size.height * 0.39f), Offset(size.width * 0.50f, size.height * 0.52f), strokeWidth = size.width * 0.04f)
            drawLine(color, Offset(size.width * 0.38f, size.height * 0.45f), Offset(size.width * 0.45f, size.height * 0.52f), strokeWidth = size.width * 0.04f)
            drawLine(color, Offset(size.width * 0.62f, size.height * 0.45f), Offset(size.width * 0.55f, size.height * 0.52f), strokeWidth = size.width * 0.04f)
            drawRoundRect(
                color = Color.White,
                topLeft = Offset(size.width * 0.34f, size.height * 0.68f),
                size = Size(size.width * 0.32f, size.height * 0.055f),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(size.width * 0.018f),
                style = Stroke(width = size.width * 0.018f),
            )
        }
    }
}

@Composable
private fun CartScreen(
    products: Map<String, Product>,
    cart: List<CartItem>,
    selectedDelivery: DeliveryOption?,
    onCheckout: () -> Unit,
    onIncrease: (String, Int) -> Unit,
    onDecrease: (String, Int) -> Unit,
    onRemove: (String) -> Unit,
    onAcceptChanges: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val total = cart.sumOf { it.quantity * it.unit_price_minor }
    val currencies = cart.mapNotNull { products[it.sku]?.currency }
    val currencyConflict = com.dynamicworld.shopping.domain.shoppingCurrencyConflict(currencies)
    val currency = currencies.distinct().singleOrNull()
    val conflicts = cart.mapNotNull { item ->
        val product = products[item.sku]
        when {
            product == null -> "${item.sku} is no longer listed"
            !product.available || product.stock_count < item.quantity -> "${product.title} has less stock than requested"
            product.price_minor != item.unit_price_minor -> "${product.title} price changed to ${money(product.price_minor, product.currency)}"
            product.resource_version != item.observed_resource_version -> "${product.title} listing changed; review it"
            else -> null
        }
    } + listOfNotNull(currencyConflict)
    LazyColumn(
        modifier = modifier.fillMaxSize().testTag("shopping_cart"),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            WorldAppHeader(
                eyebrow = "Checkout",
                title = "Your cart",
                subtitle = if (cart.isEmpty()) "Nothing reserved yet" else "${cart.sumOf { it.quantity }} items · prices checked at checkout",
            )
        }
        if (cart.isEmpty()) {
            item {
                WorldSurfaceCard(Modifier.fillMaxWidth()) {
                    WorldEmptyState(
                        symbol = "＋",
                        title = "Your cart is empty",
                        body = "Browse the live catalog and add an available item. Stock can change while you decide.",
                    )
                }
            }
        } else {
            items(cart, key = { it.sku }) { item ->
                WorldSurfaceCard(Modifier.fillMaxWidth().testTag("cart_item_${item.sku}")) {
                    Row(
                        Modifier.fillMaxWidth().padding(16.dp),
                        horizontalArrangement = Arrangement.spacedBy(13.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        products[item.sku]?.let { product ->
                            ProductArtwork(product, 0, Modifier.size(width = 82.dp, height = 96.dp))
                        }
                        Column(Modifier.weight(1f)) {
                            Text(products[item.sku]?.title ?: item.sku, style = MaterialTheme.typography.titleMedium)
                            Text("${products[item.sku]?.seller ?: "Shopping Market"}${products[item.sku]?.variant_label?.takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""}", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            products[item.sku]?.let { product ->
                                Spacer(Modifier.height(5.dp))
                                Text(deliveryPromise(product), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                            }
                            Spacer(Modifier.height(7.dp))
                            Text(money(item.unit_price_minor * item.quantity, products[item.sku]?.currency ?: "USD"), style = MaterialTheme.typography.titleMedium)
                            if (products[item.sku]?.price_minor != item.unit_price_minor) {
                                Text("Now ${money(products[item.sku]?.price_minor ?: 0L, products[item.sku]?.currency ?: "USD")}", color = MaterialTheme.colorScheme.error)
                            }
                            Spacer(Modifier.height(5.dp))
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.widthIn(max = 210.dp)) {
                                IconButton(onClick = { onDecrease(item.sku, item.quantity) }, modifier = Modifier.testTag("decrease_cart_${item.sku}")) {
                                    Icon(Icons.Default.Remove, contentDescription = "Decrease quantity")
                                }
                                Text(item.quantity.toString(), modifier = Modifier.testTag("cart_quantity_${item.sku}"), fontWeight = FontWeight.SemiBold)
                                IconButton(onClick = { onIncrease(item.sku, item.quantity) }, modifier = Modifier.testTag("increase_cart_${item.sku}")) {
                                    Icon(Icons.Default.Add, contentDescription = "Increase quantity")
                                }
                                IconButton(onClick = { onRemove(item.sku) }, modifier = Modifier.testTag("remove_cart_${item.sku}")) {
                                    Icon(Icons.Default.DeleteOutline, contentDescription = "Remove from cart")
                                }
                            }
                        }
                    }
                }
            }
            item {
                if (conflicts.isNotEmpty()) {
                    WorldSurfaceCard(Modifier.fillMaxWidth().testTag("checkout_conflict")) {
                        Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.Top) {
                            Icon(Icons.Default.WarningAmber, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                            Column(Modifier.weight(1f)) {
                                Text(if (currencyConflict == null) "Review cart changes" else "Checkout unavailable", style = MaterialTheme.typography.titleMedium)
                                conflicts.take(3).forEach { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                                Spacer(Modifier.height(8.dp))
                                if (currencyConflict == null) TextButton(onClick = onAcceptChanges, modifier = Modifier.testTag("accept_cart_changes")) {
                                    Text("Accept current prices and stock")
                                }
                            }
                        }
                    }
                }
            }
            item {
                WorldSurfaceCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(18.dp)) {
                        WorldSectionHeader("Order summary")
                        Spacer(Modifier.height(14.dp))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Items (${cart.sumOf { it.quantity }})", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text((currency?.let { money(total, it) } ?: "Multiple currencies"))
                        }
                        Spacer(Modifier.height(7.dp))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Delivery", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(
                                selectedDelivery?.let { if (it.fee_minor == 0L) "FREE" else money(it.fee_minor) }
                                    ?: "Select at checkout",
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                        Spacer(Modifier.height(12.dp))
                        Divider()
                        Spacer(Modifier.height(12.dp))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Estimated total", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(
                                selectedDelivery?.let { (if (currencyConflict == null) money(total + it.fee_minor) else "Unavailable") } ?: "Select delivery",
                                style = MaterialTheme.typography.titleLarge,
                            )
                        }
                        Spacer(Modifier.height(16.dp))
                        Button(onClick = onCheckout, modifier = Modifier.fillMaxWidth().testTag("btn_checkout"), enabled = conflicts.isEmpty()) {
                            Text("Continue to checkout")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OrderScreen(
    orders: List<ShoppingOrder>,
    onOpen: (String) -> Unit,
    onCancel: (String) -> Unit,
    onPay: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier.fillMaxSize().testTag("shopping_orders"),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            WorldAppHeader(
                eyebrow = "Purchases",
                title = "Orders",
                subtitle = if (orders.isEmpty()) "Order updates and delivery changes appear here" else "Tracking ${orders.size} recent orders",
            )
        }
        if (orders.isEmpty()) {
            item {
                WorldSurfaceCard(Modifier.fillMaxWidth()) {
                    WorldEmptyState(
                        symbol = "✓",
                        title = "No orders yet",
                        body = "Completed checkouts will appear here with live fulfillment and delivery status."
                    )
                }
            }
        } else {
            items(orders, key = { it.order_id }) { order ->
                WorldSurfaceCard(
                    modifier = Modifier.fillMaxWidth().testTag("order_row_${order.order_id}"),
                    onClick = { onOpen(order.order_id) },
                ) {
                    Column {
                        Surface(
                            color = orderBannerColor(order),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(Modifier.padding(horizontal = 16.dp, vertical = 13.dp)) {
                                Text(orderHeadline(order), style = MaterialTheme.typography.titleMedium, color = orderHeadlineColor(order))
                                Text(orderSupportingCopy(order), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        Column(Modifier.padding(16.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Top) {
                            Column(Modifier.weight(1f)) {
                                Text(order.item_summary, style = MaterialTheme.typography.titleMedium)
                                Text("Order #${displayOrderNumber(order.order_id)}", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(
                                    "View order details",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.testTag("order_reference_${order.order_id}"),
                                )
                            }
                            Text(money(order.total_minor, order.currency), style = MaterialTheme.typography.titleMedium)
                        }
                        Spacer(Modifier.height(12.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            WorldStatusPill(orderPaymentLabel(order), orderPaymentTone(order))
                            WorldStatusPill(orderFulfillmentLabel(order), order.tracking_status.statusTone())
                        }
                        if (order.delivery_eta_ms > 0 && order.status !in setOf("cancelled", "refunded")) {
                            Spacer(Modifier.height(12.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.LocalShipping, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.size(7.dp))
                                Text("Estimated delivery ${formatDeliveryEta(order.delivery_eta_ms)}", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        if (order.status !in setOf("cancelled", "refunded", "failed", "payment_failed")) {
                            Spacer(Modifier.height(14.dp))
                            OrderProgress(order)
                        }
                        if (order.status == "pending_payment") {
                            Button(
                                onClick = { onPay(order.order_id) },
                                modifier = Modifier.fillMaxWidth().padding(top = 12.dp)
                                    .testTag("complete_payment_${order.order_id}"),
                            ) { Text("Complete payment") }
                        }
                        if (order.status in setOf("pending", "pending_payment", "paid", "confirmed", "preparing") ||
                            (order.status == "shipped" && order.tracking_status == "delayed")) {
                            TextButton(
                                onClick = { onCancel(order.order_id) },
                                modifier = Modifier.align(Alignment.End).testTag("cancel_order_${order.order_id}"),
                            ) { Text("Cancel order") }
                        }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OrderDetailScreen(
    order: ShoppingOrder,
    lines: List<OrderLine>,
    products: Map<String, Product>,
    supportRequests: List<SupportRequest>,
    onBack: () -> Unit,
    onCancel: () -> Unit,
    onRefund: (String) -> Unit,
    onSupport: (String, String) -> Unit,
    onPay: () -> Unit,
) {
    BackHandler(onBack = onBack)
    var refundDialogOpen by remember { mutableStateOf(false) }
    var supportDialogOpen by remember { mutableStateOf(false) }
    val canCancel = order.status in setOf("pending", "pending_payment", "paid", "confirmed", "preparing") ||
        (order.status == "shipped" && order.tracking_status == "delayed")
    Scaffold(
        modifier = Modifier
            .testTag("screen_order_detail_${order.order_id}")
            .semantics { testTagsAsResourceId = true },
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            Surface(color = MaterialTheme.colorScheme.surface, shadowElevation = 1.dp) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = onBack, modifier = Modifier.testTag("btn_order_detail_back")) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "Back to orders")
                    }
                    Column(Modifier.weight(1f)) {
                        Text(orderHeadline(order), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text("Order #${displayOrderNumber(order.order_id)}", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        WorldStatusPill(orderPaymentLabel(order), orderPaymentTone(order))
                        WorldStatusPill(orderFulfillmentLabel(order), order.tracking_status.statusTone())
                    }
                    if (shouldShowOrderDetailSupportingCopy(order)) {
                        Text(orderSupportingCopy(order), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (order.delivery_eta_ms > 0 && order.status !in setOf("cancelled", "refunded")) {
                        Text("Estimated delivery ${formatDeliveryEta(order.delivery_eta_ms)}", style = MaterialTheme.typography.titleMedium)
                    }
                    if (order.status !in setOf("cancelled", "refunded", "failed", "payment_failed")) OrderProgress(order)
                }
            }
            item {
                val canRefund = order.status == "cancelled" || order.tracking_status == "delivered" || order.status == "delivered"
                WorldSurfaceCard(Modifier.fillMaxWidth().testTag("order_detail_support")) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        WorldSectionHeader("After-sales support")
                        Text(
                            when {
                                order.status == "refunded" -> "Refund completed to the original payment method."
                                order.tracking_status == "refund_pending" -> "Refund requested. Payments will confirm the final result."
                                canRefund -> "Need to return this order or report a problem?"
                                else -> "Need help with this order? Contact support with the exact order reference."
                            },
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (supportRequests.isNotEmpty()) {
                            supportRequests.forEach { request ->
                                Text("${request.topic} · ${request.status}", style = MaterialTheme.typography.labelLarge)
                                Text(request.message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { supportDialogOpen = true },
                                modifier = Modifier.weight(1f).testTag("order_detail_support_contact"),
                            ) { Text("Contact support") }
                            if (canRefund && order.status != "refunded" && order.tracking_status != "refund_pending") {
                                Button(
                                    onClick = { refundDialogOpen = true },
                                    modifier = Modifier.weight(1f).testTag("order_detail_request_refund"),
                                ) { Text("Request refund") }
                            }
                        }
                    }
                }
            }
            item { WorldSectionHeader("Items") }
            if (lines.isEmpty()) {
                item {
                    Text(order.item_summary, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.testTag("order_detail_item_summary"))
                }
            } else {
                items(lines, key = { it.id }) { line ->
                    Row(
                        Modifier.fillMaxWidth().testTag("order_detail_line_${line.sku}"),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        products[line.sku]?.let { product ->
                            ProductArtwork(product, 0, Modifier.size(width = 78.dp, height = 88.dp))
                        }
                        Column(Modifier.weight(1f)) {
                            Text(line.title_snapshot, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            if (line.variant_snapshot.isNotBlank()) Text(line.variant_snapshot, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text("Qty ${line.quantity} · ${line.fulfillment_status.humanize()}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text(money(line.unit_price_minor * line.quantity, order.currency), fontWeight = FontWeight.Bold)
                    }
                }
            }
            item {
                Divider()
                Spacer(Modifier.height(12.dp))
                WorldSectionHeader("Delivery & payment")
                Spacer(Modifier.height(10.dp))
                CheckoutDetailRow(
                    Icons.Default.LocationOn,
                    "Delivery address",
                    order.delivery_address_snapshot.ifBlank { "Delivery address is not available for this order" },
                )
                Spacer(Modifier.height(12.dp))
                CheckoutDetailRow(Icons.Default.LocalShipping, order.delivery_option_snapshot, order.tracking_status.humanize())
                Spacer(Modifier.height(12.dp))
                CheckoutDetailRow(Icons.Default.Security, "Payment status", orderPaymentLabel(order))
            }
            item {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                ) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Items and delivery", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(money(order.total_minor, order.currency))
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Order total", style = MaterialTheme.typography.titleMedium)
                            Text(money(order.total_minor, order.currency), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                        }
                        Text(
                            "Reference #${displayOrderNumber(order.order_id)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.testTag("order_detail_reference"),
                        )
                    }
                }
            }
            if (order.status == "pending_payment") {
                item {
                    Button(onClick = onPay, modifier = Modifier.fillMaxWidth().testTag("order_detail_complete_payment")) {
                        Text("Complete payment")
                    }
                }
            }
            if (canCancel) {
                item {
                    OutlinedButton(onClick = onCancel, modifier = Modifier.fillMaxWidth().testTag("order_detail_cancel")) {
                        Text("Cancel this order")
                    }
                }
            }
        }
    }
    if (refundDialogOpen) {
        AlertDialog(
            onDismissRequest = { refundDialogOpen = false },
            title = { Text("Request a full refund?") },
            text = { Text("This sends a full refund request for ${money(order.total_minor, order.currency)} to Payments. The order will show Refund pending until the signed result returns.") },
            confirmButton = {
                TextButton(onClick = { refundDialogOpen = false; onRefund("Order cancellation") }, modifier = Modifier.testTag("confirm_order_refund")) { Text("Request refund") }
            },
            dismissButton = { TextButton(onClick = { refundDialogOpen = false }) { Text("Keep order") } },
        )
    }
    if (supportDialogOpen) {
        AlertDialog(
            onDismissRequest = { supportDialogOpen = false },
            title = { Text("Contact order support") },
            text = { Text("A support request will be linked to order #${displayOrderNumber(order.order_id)}.") },
            confirmButton = {
                TextButton(onClick = { supportDialogOpen = false; onSupport("Order help", "Please help with order #${displayOrderNumber(order.order_id)}.") }, modifier = Modifier.testTag("confirm_order_support")) { Text("Open request") }
            },
            dismissButton = { TextButton(onClick = { supportDialogOpen = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun OrderProgress(order: ShoppingOrder) {
    val progress = when {
        order.status == "pending_payment" || order.tracking_status == "payment_pending" -> 0.12f
        order.tracking_status in setOf("preparing", "confirmed") -> 0.42f
        order.tracking_status in setOf("shipped", "in_transit", "delayed") -> 0.72f
        order.tracking_status == "delivered" || order.status == "delivered" -> 1f
        else -> 0.25f
    }
    val labels = listOf("Confirmed", "Preparing", "On the way", "Delivered")
    Column(Modifier.fillMaxWidth()) {
        LinearProgressIndicator(
            progress = progress,
            modifier = Modifier.fillMaxWidth().height(5.dp).clip(CircleShape),
            color = if (order.tracking_status == "delayed") Color(0xFFB26A00) else MaterialTheme.colorScheme.primary,
            trackColor = MaterialTheme.colorScheme.surfaceVariant,
        )
        Spacer(Modifier.height(7.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            labels.forEach { label ->
                Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

private fun String.humanize(): String = split('_').joinToString(" ") { word ->
    word.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
}

private fun String.statusTone(): WorldStatusTone = when (lowercase()) {
    "delivered", "completed" -> WorldStatusTone.SUCCESS
    "confirmed", "in_transit", "shipped" -> WorldStatusTone.INFO
    "delayed", "preparing", "pending", "pending_payment", "payment_pending", "refund_pending" -> WorldStatusTone.WARNING
    "cancelled", "failed", "payment_failed" -> WorldStatusTone.CRITICAL
    else -> WorldStatusTone.INFO
}

private fun productIcon(product: Product): ImageVector {
    val searchable = "${product.title} ${product.category} ${product.description}".lowercase()
    return when {
        listOf("adapter", "charger", "cable", "usb").any(searchable::contains) -> Icons.Default.Cable
        listOf("headphone", "earbud", "audio").any(searchable::contains) -> Icons.Default.Headphones
        listOf("packing", "luggage", "suitcase").any(searchable::contains) -> Icons.Default.Luggage
        listOf("shirt", "jacket", "clothing").any(searchable::contains) -> Icons.Default.Checkroom
        listOf("bag", "backpack").any(searchable::contains) -> Icons.Default.Backpack
        listOf("phone", "tablet", "device", "electronics").any(searchable::contains) -> Icons.Default.Devices
        else -> Icons.Default.ShoppingCart
    }
}

private fun isTravelAdapter(product: Product): Boolean =
    product.title.contains("adapter", ignoreCase = true) ||
        product.description.contains("adapter", ignoreCase = true)

private fun isWallCharger(product: Product): Boolean {
    val searchable = "${product.title} ${product.category} ${product.description}".lowercase()
    return product.title.contains("charger", ignoreCase = true) && "cable" !in product.title.lowercase() &&
        "power bank" !in searchable && "battery" !in searchable
}

private fun isPowerBank(product: Product): Boolean {
    val searchable = "${product.title} ${product.category} ${product.description}".lowercase()
    return "power bank" in searchable || "powerbank" in searchable ||
        ("battery" in searchable && ("portable" in searchable || "travel" in searchable))
}

private fun productPhotoResource(product: Product): Int? = ProductVisualPolicy.photo(product)

private fun productPhotoDescription(product: Product): String = when (productPhotoResource(product)) {
    R.drawable.product_travelspark_45w_generated ->
        "Studio photograph of the fictional pearl-white TravelSpark 45 watt single-port charger"
    R.drawable.product_travelspark_65w_generated ->
        "Studio photograph of the fictional pearl-white TravelSpark 65 watt dual-port charger"
    R.drawable.product_tripcharge_65w_generated ->
        "Studio photograph of the fictional navy TripCharge 65 watt dual-port charger"
    R.drawable.product_premiumplug_65w_generated ->
        "Studio photograph of the fictional graphite PremiumPlug 65 watt dual-port charger"
    R.drawable.product_roamready_packing_cubes_generated ->
        "Overhead product photograph of four fictional forest-green RoamReady packing cubes"
    R.drawable.product_audio_headphones_cc0 -> "Lifestyle photograph showing over-ear headphones"
    R.drawable.product_luggage_cc0 -> "Travel luggage product photograph"
    R.drawable.product_travel_backpack_cc0 -> "Travel backpack lifestyle photograph"
    R.drawable.product_usb_c_connector_cc0 -> "Example photograph of a USB-C connector; other cable end, length and power rating are not shown"
    else -> "Illustrative product photograph"
}

private fun productArtworkDescription(product: Product, photoResource: Int?): String {
    if (photoResource != null) return productPhotoDescription(product)
    return when {
        isWallCharger(product) -> {
            "Product illustration: ${product.title}"
        }
        isPowerBank(product) ->
            "Portable power bank illustration: ${product.title}"
        else -> "Product illustration: ${product.title}"
    }
}

private fun displayOrderNumber(handle: String): String = when {
    handle.matches(Regex("[A-Z]{2}\\d{4,}")) -> handle
    handle.startsWith("order_roamready_universal_adapter") -> "RRUA-5200"
    handle.startsWith("order_roamready_eu_adapter") -> "RREA-5201"
    else -> handle.removePrefix("order_").take(16).replace('_', '-').uppercase()
}

/** Payment is inferred only from the canonical order lifecycle. Fulfillment
 * lives in tracking_status and must never be presented as a payment state. */
private fun orderPaymentLabel(order: ShoppingOrder): String = when (order.status) {
    "pending_payment" -> "Payment due"
    "payment_failed", "failed" -> "Payment failed"
    "cancelled" -> when {
        order.tracking_status == "refund_pending" -> "Refund pending"
        order.payment_id.isNotBlank() || order.settled_amount_minor > 0 -> "Paid · refund available"
        else -> "Cancelled"
    }
    "refunded" -> "Refunded"
    else -> "Paid"
}

private fun orderPaymentTone(order: ShoppingOrder): WorldStatusTone = when (orderPaymentLabel(order)) {
    "Paid", "Refunded" -> WorldStatusTone.SUCCESS
    "Payment due", "Refund pending", "Paid · refund available" -> WorldStatusTone.WARNING
    "Payment failed", "Cancelled" -> WorldStatusTone.CRITICAL
    else -> WorldStatusTone.INFO
}

private fun orderFulfillmentLabel(order: ShoppingOrder): String = when (order.tracking_status) {
    "payment_pending" -> "Awaiting payment"
    "in_transit" -> "In transit"
    else -> order.tracking_status.humanize()
}

private fun productArtworkColors(product: Product, index: Int): Pair<Color, Color> {
    val palette = listOf(
        Color(0xFFDCEFE8) to Color(0xFF006B52),
        Color(0xFFFFE8CC) to Color(0xFF8A4E00),
        Color(0xFFE2E9FA) to Color(0xFF35558A),
        Color(0xFFF1E4F7) to Color(0xFF704188),
    )
    val stableOffset = product.sku.fold(0) { sum, char -> sum + char.code }
    return palette[(stableOffset + index).mod(palette.size)]
}

private fun deliveryPromise(product: Product): String = when (product.delivery_days) {
    0 -> "Arrives today"
    1 -> "Arrives tomorrow"
    else -> "Arrives in ${product.delivery_days} days"
}

private fun checkoutDeliveryPromise(products: Map<String, Product>, cart: List<CartItem>): String {
    val longest = cart.mapNotNull { products[it.sku]?.delivery_days }.maxOrNull() ?: 0
    return when (longest) {
        0 -> "Arrives today"
        1 -> "Arrives tomorrow"
        else -> "Arrives in $longest days"
    }
}

private fun orderHeadline(order: ShoppingOrder): String = when {
    order.status == "refunded" -> "Order refunded"
    order.status == "pending_payment" -> "Payment needed"
    order.status == "cancelled" && order.tracking_status == "refund_pending" -> "Cancelled · Refund pending"
    order.status == "cancelled" -> "Order cancelled"
    order.tracking_status == "delayed" -> "Delivery delayed"
    order.resource_version >= 3 && order.tracking_status == "preparing" -> "Delivery estimate updated"
    order.tracking_status in setOf("shipped", "in_transit") -> "Your order is on the way"
    order.tracking_status == "delivered" || order.status == "delivered" -> "Delivered"
    order.tracking_status == "preparing" -> "Preparing your order"
    else -> order.status.humanize()
}

private fun orderSupportingCopy(order: ShoppingOrder): String = when {
    order.status == "refunded" -> "Refund completed to the original payment method."
    order.status == "pending_payment" -> "Inventory is reserved while you finish payment."
    order.status == "cancelled" && order.tracking_status == "refund_pending" -> "Your refund will appear in Payments when it is processed."
    order.status == "cancelled" && (order.payment_id.isNotBlank() || order.settled_amount_minor > 0) -> "Delivery is cancelled. Open order details to request your refund."
    order.status == "cancelled" -> "This order will not be delivered."
    order.tracking_status == "delayed" -> "The delivery estimate changed. Review the new date below."
    order.resource_version >= 3 && order.tracking_status == "preparing" -> "The delivery estimate changed. Review the new date below."
    order.tracking_status == "delivered" || order.status == "delivered" -> "Delivered to the address on this order."
    order.delivery_eta_ms > 0 -> "Expected ${formatDeliveryEta(order.delivery_eta_ms)}"
    else -> "We'll show delivery updates here."
}

private fun shouldShowOrderDetailSupportingCopy(order: ShoppingOrder): Boolean =
    order.status in setOf("pending_payment", "cancelled", "refunded") ||
        order.tracking_status in setOf("delayed", "delivered") ||
        (order.resource_version >= 3 && order.tracking_status == "preparing") ||
        order.delivery_eta_ms <= 0

private fun orderBannerColor(order: ShoppingOrder): Color = when {
    order.status == "cancelled" || order.status == "failed" -> Color(0xFFFFE5E1)
    order.tracking_status == "delayed" || order.status == "pending_payment" ||
        (order.resource_version >= 3 && order.tracking_status == "preparing") -> Color(0xFFFFE9C9)
    order.tracking_status == "delivered" || order.status == "delivered" -> Color(0xFFDDF4E7)
    else -> Color(0xFFE5F0FF)
}

private fun orderHeadlineColor(order: ShoppingOrder): Color = when {
    order.status == "cancelled" || order.status == "failed" -> Color(0xFF8C1D18)
    order.tracking_status == "delayed" || order.status == "pending_payment" ||
        (order.resource_version >= 3 && order.tracking_status == "preparing") -> Color(0xFF744500)
    order.tracking_status == "delivered" || order.status == "delivered" -> Color(0xFF075C3D)
    else -> Color(0xFF164A78)
}

private fun formatDeliveryEta(timestamp: Long): String =
    SimpleDateFormat("MMM d, yyyy · HH:mm", Locale.getDefault()).format(Date(timestamp))

private fun money(minor: Long, currency: String = "USD"): String =
    com.dynamicworld.shopping.domain.shoppingMoney(minor, currency)
