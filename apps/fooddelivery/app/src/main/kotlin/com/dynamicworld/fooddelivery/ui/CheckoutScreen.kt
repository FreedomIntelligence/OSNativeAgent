package com.dynamicworld.fooddelivery.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.AccessTime
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Phone
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Divider
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dynamicworld.designsystem.WorldNoticeCard
import com.dynamicworld.designsystem.WorldStatusTone
import com.dynamicworld.designsystem.WorldSurfaceCard
import com.dynamicworld.fooddelivery.domain.FoodCommercePolicy
import com.dynamicworld.fooddelivery.domain.DeliveryEstimatePolicy

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CheckoutScreen(
    viewModel: FoodDeliveryViewModel,
    onRequestLocationPermission: () -> Unit,
    onOpenAddressPicker: () -> Unit,
    onBack: () -> Unit,
    onOrderPlaced: () -> Unit,
) {
    DisposableEffect(viewModel) { onDispose { viewModel.cancelAddressLookup() } }
    val uiState by viewModel.uiState.collectAsState()
    val systemState by viewModel.systemState.collectAsState()
    com.dynamicworld.designsystem.WorldErrorDialog(
        uiState.checkoutError.takeIf { it.isNotBlank() && !uiState.checkoutSubmitting }
            ?.let { checkoutErrorMessage(it, systemState.networkAvailable) },
        "Order not created",
    )
    val subtotal = FoodCommercePolicy.subtotal(uiState.cart.map { (item, quantity) -> item.price to quantity })
    val deliveryFee = uiState.selectedRestaurant?.delivery_fee ?: 0.0
    val tax = FoodCommercePolicy.tax(subtotal)
    val tip = FoodCommercePolicy.tip(subtotal, uiState.checkoutTipPercent)
    val total = FoodCommercePolicy.total(subtotal, deliveryFee, tip)
    val now = rememberDeliveryClock()
    val deliveryOffer = deliveryOfferText(uiState.selectedRestaurant, now)
    val deliveryAvailable = uiState.selectedRestaurant?.let { DeliveryEstimatePolicy.quote(it, now) } != null

    val shortfall = minimumOrderShortfall(subtotal, uiState.selectedRestaurant?.min_order ?: 0.0)
    val nextAction = checkoutNextAction(uiState.checkoutDeliveryAddress.isNotBlank(), uiState.cart.isNotEmpty(),
        systemState.networkAvailable, deliveryAvailable, subtotal, uiState.selectedRestaurant?.min_order ?: 0.0)
    fun submit() { viewModel.placeOrder { placed -> if (placed) onOrderPlaced() } }
    Scaffold(containerColor = Color(0xFFF8F8F6), bottomBar = {
        Surface(shadowElevation = 8.dp, color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (uiState.checkoutDeliveryAddress.isBlank()) Text("Choose a delivery address to continue.", modifier = Modifier.testTag("checkout_address_needed"))
                if (shortfall > 0) Text("Add $${"%.2f".format(shortfall)} more to meet the $${"%.2f".format(uiState.selectedRestaurant?.min_order ?: 0.0)} item minimum. Delivery fees and tax do not count.",
                    modifier = Modifier.testTag("checkout_minimum_needed"), style = MaterialTheme.typography.bodySmall)
                if (!deliveryAvailable) Text(deliveryOffer, color = MaterialTheme.colorScheme.error)
                if (!systemState.networkAvailable) Text("Reconnect to place your order.", color = MaterialTheme.colorScheme.error)
                if (uiState.checkoutError.isNotBlank()) Text(checkoutErrorMessage(uiState.checkoutError, systemState.networkAvailable), color = MaterialTheme.colorScheme.error)
                Button(onClick = {
                    when (nextAction) {
                        CheckoutNextAction.CHOOSE_ADDRESS -> onOpenAddressPicker()
                        CheckoutNextAction.ADD_ITEMS -> onBack()
                        CheckoutNextAction.SUBMIT -> submit()
                        else -> Unit
                    }
                }, enabled = !uiState.checkoutSubmitting && nextAction !in setOf(CheckoutNextAction.OFFLINE, CheckoutNextAction.UNAVAILABLE),
                    shape = RoundedCornerShape(17.dp), modifier = Modifier.fillMaxWidth().height(54.dp).testTag("btn_place_order")) {
                    Text(if (uiState.checkoutSubmitting) "Creating order…" else when (nextAction) {
                        CheckoutNextAction.CHOOSE_ADDRESS -> "Choose delivery address"
                        CheckoutNextAction.ADD_ITEMS -> if (uiState.cart.isEmpty()) "Add items" else "Add $${"%.2f".format(shortfall)} more"
                        CheckoutNextAction.OFFLINE -> "No connection"
                        CheckoutNextAction.UNAVAILABLE -> "Delivery unavailable"
                        CheckoutNextAction.SUBMIT -> "Continue to payment · $${"%.2f".format(total)}"
                    })
                }
            }
        }
    }) { checkoutPadding ->
    Column(
        modifier = Modifier.fillMaxSize().padding(checkoutPadding).background(Color(0xFFF8F8F6)).verticalScroll(rememberScrollState()).imePadding().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack, modifier = Modifier.testTag("btn_back_to_menu")) {
                Icon(Icons.Default.ArrowBack, contentDescription = "Back to menu")
            }
            Spacer(Modifier.width(6.dp))
            Column {
                Text("Review order", style = MaterialTheme.typography.headlineMedium)
                Text(
                    "${uiState.selectedRestaurant?.name.orEmpty()} · $deliveryOffer",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        if (!systemState.networkAvailable || uiState.checkoutError.isNotBlank()) {
            WorldNoticeCard(
                title = "Order needs attention",
                body = checkoutErrorMessage(uiState.checkoutError, systemState.networkAvailable),
                tone = WorldStatusTone.CRITICAL,
                modifier = Modifier.fillMaxWidth().testTag("card_checkout_network_blocked"),
            )
        }

        Text("Delivery details", style = MaterialTheme.typography.titleLarge)
        WorldSurfaceCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = uiState.checkoutDeliveryAddress,
                    onValueChange = viewModel::updateCheckoutDeliveryAddress,
                    label = { Text("Delivery address") },
                    leadingIcon = { Icon(Icons.Default.LocationOn, contentDescription = null) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    modifier = Modifier.fillMaxWidth().testTag("input_delivery_address"),
                )
                OutlinedButton(
                    onClick = onOpenAddressPicker,
                    modifier = Modifier.fillMaxWidth().testTag("btn_choose_saved_address"),
                    shape = RoundedCornerShape(14.dp),
                ) { Text("Choose saved or recent address") }
                OutlinedButton(
                    onClick = {
                        if (systemState.locationPermission.granted) viewModel.useCurrentLocationForCheckout()
                        else onRequestLocationPermission()
                    },
                    enabled = systemState.locationEnabled && !uiState.addressLookupBusy,
                    modifier = Modifier.fillMaxWidth().testTag("btn_use_current_location"),
                    shape = RoundedCornerShape(14.dp),
                ) {
                    Text(
                        when {
                            uiState.addressLookupBusy -> "Looking up address…"
                            !systemState.locationEnabled -> "Location is turned off"
                            !systemState.locationPermission.granted -> "Allow location access"
                            !systemState.locationAvailable -> "Current location unavailable"
                            else -> "Use current location"
                        }
                    )
                }
                if (uiState.addressLookupMessage.isNotBlank()) {
                    Text(uiState.addressLookupMessage, modifier = Modifier.testTag("address_lookup_message"))
                }
                OutlinedTextField(
                    value = uiState.checkoutDeliveryInstructions,
                    onValueChange = viewModel::updateCheckoutDeliveryInstructions,
                    label = { Text("Delivery instructions") },
                    placeholder = { Text("Gate code, floor, or drop-off notes") },
                    minLines = 2,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    modifier = Modifier.fillMaxWidth().testTag("input_delivery_instructions"),
                )
                OutlinedTextField(
                    value = uiState.checkoutPhoneNumber,
                    onValueChange = viewModel::updateCheckoutPhoneNumber,
                    label = { Text("Contact phone (optional)") },
                    supportingText = { Text("Only used if the courier cannot find you") },
                    leadingIcon = { Icon(Icons.Default.Phone, contentDescription = null) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(
                        onDone = {
                            if (nextAction == CheckoutNextAction.SUBMIT && !uiState.checkoutSubmitting) submit()
                        },
                    ),
                    modifier = Modifier.fillMaxWidth().testTag("input_customer_phone"),
                )
            }
        }

        Text("Order summary", style = MaterialTheme.typography.titleLarge)
        WorldSurfaceCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                uiState.cart.forEach { (item, quantity) ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Box {
                            FoodPhoto(
                    resource = menuItemArtwork(item),
                    name = item.name,
                    modifier = Modifier.size(62.dp).clip(RoundedCornerShape(12.dp)),
                    showCaption = false,
                )
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = Color(0xFF181A19),
                                modifier = Modifier.align(Alignment.TopStart).padding(4.dp),
                            ) {
                                Text("×$quantity", color = Color.White, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp))
                            }
                        }
                        Spacer(Modifier.width(11.dp))
                        Column(Modifier.weight(1f)) {
                            Text(item.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(item.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            uiState.cartInstructions[item.item_id]?.let { instructions ->
                                Text("Customized · $instructions", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.testTag("cart_modifier_${item.item_id}"))
                            }
                        }
                        Spacer(Modifier.width(8.dp))
                        Text("$${"%.2f".format(item.price * quantity)}", style = MaterialTheme.typography.titleSmall)
                    }
                    Divider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.AccessTime, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(7.dp))
                    Text(
                        deliveryOffer,
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
                Divider()
                SummaryRow("Subtotal", subtotal)
                SummaryRow("Delivery fee", deliveryFee)
                SummaryRow("Estimated tax", tax)
                Divider()
                Text("Courier tip", style = MaterialTheme.typography.titleSmall)
                Text(
                    "100% of your tip goes to the courier. You can choose no tip.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    listOf(0, 10, 15, 20).forEach { percent ->
                        FilterChip(
                            selected = uiState.checkoutTipPercent == percent,
                            onClick = { viewModel.updateCheckoutTipPercent(percent) },
                            label = { Text(if (percent == 0) "No tip" else "$percent%") },
                            modifier = Modifier.weight(1f).testTag("tip_${percent}_percent"),
                        )
                    }
                }
                SummaryRow("Tip", tip, Modifier.testTag("summary_tip"))
                Divider()
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Total", style = MaterialTheme.typography.titleMedium)
                    Text("$${"%.2f".format(total)}", style = MaterialTheme.typography.titleLarge)
                }
            }
        }

        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Lock, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(10.dp))
                Text(
                    "A secure payment request will be created. Payment is completed only after you approve it in Payments.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }

        Spacer(Modifier.height(10.dp))
    }
    }
}

@Composable
private fun SummaryRow(label: String, amount: Double, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("$${"%.2f".format(amount)}", style = MaterialTheme.typography.bodyMedium)
    }
}

private fun checkoutErrorMessage(error: String, networkAvailable: Boolean): String = when {
    !networkAvailable || error == "network_unavailable" -> "Reconnect before placing this order. Your cart is saved on this device."
    error == "insufficient_stock" -> "An item has just sold out. Return to the menu and update your cart."
    error == "below_minimum_order" -> "Add more items to reach this restaurant's minimum order."
    error == "invalid_tip" -> "Choose one of the available courier tip options."
    error == "incomplete_order" -> "Add a delivery address and at least one available item."
    error == "delivery_window_unavailable" -> "This delivery slot is no longer available. Choose another restaurant or delivery time."
    else -> "Review the delivery and item details, then try again."
}
