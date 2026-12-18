package com.dynamicworld.fooddelivery.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.room.invalidationTrackerFlow
import androidx.room.withTransaction
import com.dynamicworld.fooddelivery.database.FoodDeliveryDatabase
import com.dynamicworld.fooddelivery.database.entities.MenuItem
import com.dynamicworld.fooddelivery.database.entities.MerchantReview
import com.dynamicworld.fooddelivery.database.entities.Order
import com.dynamicworld.fooddelivery.database.entities.OrderItem
import com.dynamicworld.fooddelivery.database.entities.Restaurant
import com.dynamicworld.fooddelivery.database.entities.FoodRating
import com.dynamicworld.fooddelivery.database.entities.FoodSupportRequest
import com.dynamicworld.fooddelivery.database.entities.DeliveryAssignment
import com.dynamicworld.fooddelivery.database.entities.DeliveryCourier
import com.dynamicworld.fooddelivery.database.entities.DeliveryLocationSample
import com.dynamicworld.fooddelivery.database.entities.DeliveryRoute
import com.dynamicworld.fooddelivery.domain.FoodDomainService
import com.dynamicworld.fooddelivery.domain.PlaceOrderItem
import com.dynamicworld.fooddelivery.domain.PlaceOrderRequest
import com.dynamicworld.systemstate.AndroidSystemState
import com.dynamicworld.systemstate.AndroidSystemStateReader
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import java.util.UUID
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

data class FoodDeliveryUiState(
    val nearbyOnly: Boolean = false,
    val restaurants: List<Restaurant> = emptyList(),
    val restaurantDirectory: List<Restaurant> = emptyList(),
    val selectedRestaurant: Restaurant? = null,
    val menuItems: List<MenuItem> = emptyList(),
    val searchMenuItems: List<MenuItem> = emptyList(),
    val merchantReviews: List<MerchantReview> = emptyList(),
    val cart: List<Pair<MenuItem, Int>> = emptyList(),
    val cartInstructions: Map<Long, String> = emptyMap(),
    val orders: List<Order> = emptyList(),
    val selectedOrder: Order? = null,
    val selectedOrderCheckoutSummary: String = "",
    val orderItems: List<OrderItem> = emptyList(),
    val selectedOrderMenuItems: List<MenuItem> = emptyList(),
    val selectedOrderRating: FoodRating? = null,
    val selectedOrderSupport: List<FoodSupportRequest> = emptyList(),
    val selectedDeliveryAssignment: DeliveryAssignment? = null,
    val selectedCourier: DeliveryCourier? = null,
    val selectedDeliveryRoute: DeliveryRoute? = null,
    val selectedLocationSamples: List<DeliveryLocationSample> = emptyList(),
    val checkoutPhoneNumber: String = "",
    val checkoutDeliveryAddress: String = "",
    val checkoutDeliveryInstructions: String = "",
    val checkoutTipPercent: Int = 0,
    val checkoutError: String = "",
    val checkoutSubmitting: Boolean = false,
    val lastPlacedOrderHandle: String = "",
    val addressLookupBusy: Boolean = false,
    val addressLookupMessage: String = "",
)

internal fun reconcileFoodDeliveryUiState(
    current: FoodDeliveryUiState,
    observedSelectedRestaurantId: Long?,
    observedSelectedOrderId: Long?,
    visibleRestaurants: List<Restaurant>,
    restaurantDirectory: List<Restaurant>,
    selectedRestaurant: Restaurant?,
    selectedRestaurantMenuItems: List<MenuItem>,
    merchantReviews: List<MerchantReview> = emptyList(),
    searchMenuItems: List<MenuItem> = emptyList(),
    orders: List<Order>,
    selectedOrder: Order?,
    selectedOrderItems: List<OrderItem>,
    selectedOrderMenuItems: List<MenuItem>,
    selectedOrderRating: FoodRating? = null,
    selectedOrderSupport: List<FoodSupportRequest> = emptyList(),
    selectedDeliveryAssignment: DeliveryAssignment? = null,
    selectedCourier: DeliveryCourier? = null,
    selectedDeliveryRoute: DeliveryRoute? = null,
    selectedLocationSamples: List<DeliveryLocationSample> = emptyList(),
): FoodDeliveryUiState {
    val restaurantSelectionIsCurrent =
        current.selectedRestaurant?.restaurant_id == observedSelectedRestaurantId
    val orderSelectionIsCurrent = current.selectedOrder?.order_id == observedSelectedOrderId
    val refreshedMenuById = selectedRestaurantMenuItems.associateBy(MenuItem::item_id)
    val refreshedCart = when {
        !restaurantSelectionIsCurrent -> current.cart
        selectedRestaurant == null -> emptyList()
        else -> current.cart.mapNotNull { (item, quantity) ->
            refreshedMenuById[item.item_id]?.let { fresh -> fresh to quantity }
        }
    }
    val refreshedCartIds = refreshedCart.map { it.first.item_id }.toSet()
    return current.copy(
        restaurants = visibleRestaurants,
        searchMenuItems = searchMenuItems,
        restaurantDirectory = restaurantDirectory,
        selectedRestaurant = if (restaurantSelectionIsCurrent) {
            selectedRestaurant
        } else {
            current.selectedRestaurant
        },
        menuItems = if (restaurantSelectionIsCurrent) {
            selectedRestaurantMenuItems
        } else {
            current.menuItems
        },
        merchantReviews = merchantReviews,
        cart = refreshedCart,
        cartInstructions = current.cartInstructions.filterKeys { it in refreshedCartIds },
        orders = orders,
        selectedOrder = if (orderSelectionIsCurrent) selectedOrder else current.selectedOrder,
        orderItems = if (orderSelectionIsCurrent) selectedOrderItems else current.orderItems,
        selectedOrderMenuItems = if (orderSelectionIsCurrent) {
            selectedOrderMenuItems
        } else {
            current.selectedOrderMenuItems
        },
        selectedOrderRating = if (orderSelectionIsCurrent) selectedOrderRating else current.selectedOrderRating,
        selectedOrderSupport = if (orderSelectionIsCurrent) selectedOrderSupport else current.selectedOrderSupport,
        selectedDeliveryAssignment = if (orderSelectionIsCurrent) selectedDeliveryAssignment else current.selectedDeliveryAssignment,
        selectedCourier = if (orderSelectionIsCurrent) selectedCourier else current.selectedCourier,
        selectedDeliveryRoute = if (orderSelectionIsCurrent) selectedDeliveryRoute else current.selectedDeliveryRoute,
        selectedLocationSamples = if (orderSelectionIsCurrent) selectedLocationSamples else current.selectedLocationSamples,
    )
}

class FoodDeliveryViewModel(
    application: Application,
    private val database: FoodDeliveryDatabase,
) : AndroidViewModel(application) {
    private val _uiState = MutableStateFlow(FoodDeliveryUiState())
    val uiState: StateFlow<FoodDeliveryUiState> = _uiState
    private val systemStateReader = AndroidSystemStateReader(application).start()
    val systemState: StateFlow<AndroidSystemState> = systemStateReader.state
    private val domainService = FoodDomainService(application.applicationContext, database)
    private val canonicalRefreshMutex = Mutex()
    private var addressLookupJob: Job? = null

    init {
        viewModelScope.launch {
            database.invalidationTrackerFlow(
                "restaurants",
                "menu_items",
                "orders",
                "order_items",
                "food_ratings",
                "merchant_reviews",
                "food_support_requests",
                "delivery_couriers",
                "delivery_assignments",
                "delivery_routes",
                "delivery_location_samples",
            ).collectLatest {
                refreshAll()
            }
        }
        viewModelScope.launch {
            // Closed or dynamically removed restaurants must not reset a user's orders/data.
            if (database.appRuntimeStateDao().get("logical_time_ms") == null) {
                domainService.reset("local_bootstrap_${System.currentTimeMillis()}")
            } else {
                domainService.deliverPendingEffects()
                domainService.reconcileTime()
            }
            refreshAll()
        }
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
        database.appRuntimeStateDao().insert(com.dynamicworld.fooddelivery.database.entities.AppRuntimeState(
            "gui_pending_v1:$key", org.json.JSONObject().put("operation_id", operation)
                .put("request", encoded).put("episode", episode).toString()))
        operation
    }

    private suspend fun acknowledgeGuiOperation(key: String, operationId: String) = database.withTransaction {
        val prior = database.appRuntimeStateDao().get("gui_pending_v1:$key")?.value
            ?.let { org.json.JSONObject(it) }
        if (prior?.optString("operation_id") == operationId && database.foodOperationDao().get(operationId) != null) {
            database.appRuntimeStateDao().delete("gui_pending_v1:$key")
        }
    }

    override fun onCleared() {
        super.onCleared()
        systemStateReader.close()
    }

    fun currentLocationLabel(): String = systemState.value.location?.coordinateLabel().orEmpty()

    fun currentServiceArea(): String {
        val location = systemState.value.location ?: return ""
        return serviceAreaProjection(location.latitude, location.longitude)?.id.orEmpty()
    }

    fun refreshLocationPermission() = systemStateReader.refreshPermissionState()

    fun updateCheckoutDeliveryAddress(address: String) {
        cancelAddressLookup()
        _uiState.value = _uiState.value.copy(
            checkoutDeliveryAddress = address,
            checkoutError = "",
        )
    }

    fun updateCheckoutDeliveryInstructions(instructions: String) {
        _uiState.value = _uiState.value.copy(checkoutDeliveryInstructions = instructions)
    }

    fun updateCheckoutPhoneNumber(phone: String) {
        _uiState.value = _uiState.value.copy(checkoutPhoneNumber = phone)
    }

    fun cancelAddressLookup() {
        addressLookupJob?.cancel()
        addressLookupJob = null
        _uiState.value = _uiState.value.copy(addressLookupBusy = false)
    }

    fun useCurrentLocationForCheckout(onResolved: (String) -> Unit = {}) {
        cancelAddressLookup()
        val state = systemState.value
        val location = state.location
        if (!state.locationAvailable || location == null) {
            _uiState.value = _uiState.value.copy(addressLookupMessage =
                "Current location unavailable. Enter or choose a delivery address.")
            return
        }
        _uiState.value = _uiState.value.copy(addressLookupBusy = true,
            addressLookupMessage = "Looking up a street address…")
        addressLookupJob = viewModelScope.launch {
            val address = resolveDeliveryAddress(getApplication(), location.latitude, location.longitude)
            _uiState.value = _uiState.value.copy(addressLookupBusy = false,
                addressLookupMessage = if (address == null)
                    "Couldn't resolve a street address. Enter or choose your delivery address."
                else "Check the address and add your building, unit or entrance before ordering.")
            if (address != null) {
                _uiState.value = _uiState.value.copy(checkoutDeliveryAddress = address, checkoutError = "")
                onResolved(address)
            }
        }
    }

    fun loadRestaurants() {
        _uiState.value = _uiState.value.copy(nearbyOnly = false)
        viewModelScope.launch {
            refreshAll()
        }
    }

    fun loadNearbyRestaurants() {
        _uiState.value = _uiState.value.copy(nearbyOnly = true)
        viewModelScope.launch {
            refreshAll()
        }
    }

    fun selectRestaurant(restaurant: Restaurant) {
        viewModelScope.launch {
            val menuItems = database.menuItemDao().getByRestaurant(restaurant.restaurant_id)
            _uiState.value = _uiState.value.copy(
                selectedRestaurant = restaurant,
                menuItems = menuItems,
                cart = emptyList(),
                cartInstructions = emptyMap(),
            )
        }
    }

    fun addToCart(item: MenuItem, specialInstructions: String? = null): Boolean = addToCart(item, 1, specialInstructions)

    fun addToCart(item: MenuItem, quantity: Int, specialInstructions: String?): Boolean {
        val latest = _uiState.value.menuItems.firstOrNull { it.item_id == item.item_id } ?: return false
        val current = _uiState.value.cart.toMutableList()
        val index = current.indexOfFirst { it.first.item_id == item.item_id }
        val oldQuantity = current.getOrNull(index)?.second ?: 0
        val total = cartQuantityAfterAdd(oldQuantity, quantity, latest.stock_count, latest.is_available) ?: return false
        if (index >= 0) current[index] = latest to total else current += latest to total
        val instructions = _uiState.value.cartInstructions.toMutableMap()
        if (specialInstructions != null) {
            if (specialInstructions.isBlank()) instructions.remove(item.item_id)
            else instructions[item.item_id] = specialInstructions.trim()
        }
        _uiState.value = _uiState.value.copy(cart = current, cartInstructions = instructions)
        return true
    }

    fun removeFromCart(item: MenuItem) {
        val current = _uiState.value.cart.toMutableList()
        val index = current.indexOfFirst { it.first.item_id == item.item_id }
        if (index >= 0) {
            val (existing, quantity) = current[index]
            if (quantity > 1) current[index] = existing to (quantity - 1) else current.removeAt(index)
        }
        val instructions = _uiState.value.cartInstructions.toMutableMap()
        if (current.none { it.first.item_id == item.item_id }) instructions.remove(item.item_id)
        _uiState.value = _uiState.value.copy(cart = current, cartInstructions = instructions)
    }

    fun clearCart() {
        _uiState.value = _uiState.value.copy(cart = emptyList(), cartInstructions = emptyMap())
    }

    fun placeOrder(onFinished: (Boolean) -> Unit = {}) {
        val snapshot = _uiState.value
        if (snapshot.checkoutSubmitting) return
        _uiState.value = snapshot.copy(checkoutSubmitting = true)
        viewModelScope.launch {
            try {
                if (!systemState.value.networkAvailable) {
                    _uiState.value = _uiState.value.copy(checkoutError = "network_unavailable", checkoutSubmitting = false)
                    onFinished(false)
                    return@launch
                }
                val restaurant = snapshot.selectedRestaurant
                if (restaurant == null || snapshot.cart.isEmpty() || snapshot.checkoutDeliveryAddress.isBlank()) {
                    _uiState.value = _uiState.value.copy(checkoutError = "incomplete_order", checkoutSubmitting = false)
                    onFinished(false)
                    return@launch
                }
                _uiState.value = _uiState.value.copy(checkoutSubmitting = true, checkoutError = "")
                val request = PlaceOrderRequest(
                        restaurant.restaurant_id,
                        snapshot.cart.map { (item, quantity) ->
                            PlaceOrderItem(item.item_id, quantity, snapshot.cartInstructions[item.item_id].orEmpty())
                        },
                        snapshot.checkoutDeliveryAddress,
                        snapshot.checkoutDeliveryInstructions,
                        snapshot.checkoutPhoneNumber,
                        snapshot.checkoutTipPercent,
                    )
                val operationId = reserveGuiOperation("place", request)
                val receipt = domainService.placeOrder(request, operationId, "gui")
                if (receipt.status == "succeeded") {
                    _uiState.value = _uiState.value.copy(
                        cart = emptyList(),
                        cartInstructions = emptyMap(),
                        checkoutPhoneNumber = "",
                        checkoutDeliveryAddress = "",
                        checkoutDeliveryInstructions = "",
                        checkoutTipPercent = 0,
                        checkoutSubmitting = false,
                        lastPlacedOrderHandle = receipt.objectHandle,
                    )
                    refreshAll()
                    onFinished(true)
                } else {
                    _uiState.value = _uiState.value.copy(
                        checkoutSubmitting = false,
                        checkoutError = receipt.error,
                    )
                    onFinished(false)
                }
                acknowledgeGuiOperation("place", operationId)
            } catch (failure: Exception) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                _uiState.value = _uiState.value.copy(checkoutSubmitting = false, checkoutError = "order_creation_failed")
                onFinished(false)
            }
        }
    }

    fun updateCheckoutTipPercent(percent: Int) {
        if (percent in setOf(0, 10, 15, 20)) {
            _uiState.value = _uiState.value.copy(checkoutTipPercent = percent, checkoutError = "")
        }
    }

    fun preparePaymentReview(onReady: () -> Unit) {
        viewModelScope.launch { domainService.reconcilePaymentHandoffs(); onReady() }
    }

    fun loadOrders() {
        viewModelScope.launch {
            domainService.reconcileTime()
            domainService.reconcilePaymentHandoffs()
            _uiState.value = _uiState.value.copy(orders = database.orderDao().getAll())
        }
    }

    /** Re-read canonical Room state for provider/world updates arriving cross-process. */
    fun refreshCanonicalState() {
        viewModelScope.launch {
            if (!canonicalRefreshMutex.tryLock()) return@launch
            try {
                refreshAll()
            } finally {
                canonicalRefreshMutex.unlock()
            }
        }
    }

    fun selectOrder(order: Order) {
        viewModelScope.launch {
            val fresh = database.orderDao().getById(order.order_id) ?: order
            val orderItems = database.orderItemDao().getByOrder(fresh.order_id)
            val menuItems = database.menuItemDao().getByRestaurant(fresh.restaurant_id)
            val rating = database.foodRatingDao().getByOrder(fresh.order_id)
            val support = database.foodSupportRequestDao().getForOrder(fresh.order_id)
            val assignment = database.deliveryAssignmentDao().getByOrder(fresh.order_id)
            val courier = assignment?.let { database.deliveryCourierDao().getById(it.courier_id) }
            val route = assignment?.let { database.deliveryRouteDao().getByAssignment(it.assignment_id) }
            val samples = route?.let { database.deliveryLocationSampleDao().getForRoute(it.route_id) }.orEmpty()
            val originalCheckout = database.appRuntimeStateDao().get(
                com.dynamicworld.paymentprotocol.CheckoutSummary.key(fresh.order_handle))?.value.orEmpty()
            _uiState.value = _uiState.value.copy(
                selectedOrder = fresh,
                selectedOrderCheckoutSummary = originalCheckout,
                orderItems = orderItems,
                selectedOrderMenuItems = menuItems,
                selectedOrderRating = rating,
                selectedOrderSupport = support,
                selectedDeliveryAssignment = assignment,
                selectedCourier = courier,
                selectedDeliveryRoute = route,
                selectedLocationSamples = samples,
            )
        }
    }

    fun submitRating(stars: Int, comment: String, onFinished: (Boolean) -> Unit = {}) {
        val order = _uiState.value.selectedOrder ?: return onFinished(false)
        viewModelScope.launch {
            val key = "rating:${order.order_handle}"
            val operationId = reserveGuiOperation(key, mapOf("stars" to stars, "comment" to comment))
            val receipt = domainService.submitRating(order.order_handle, stars, comment, operationId, "gui")
            acknowledgeGuiOperation(key, operationId)
            _uiState.value = _uiState.value.copy(selectedOrderRating = database.foodRatingDao().getByOrder(order.order_id))
            onFinished(receipt.status == "succeeded")
        }
    }

    fun openSupport(topic: String, message: String, onFinished: (Boolean) -> Unit = {}) {
        val order = _uiState.value.selectedOrder ?: return onFinished(false)
        viewModelScope.launch {
            val key = "support:${order.order_handle}"
            val operationId = reserveGuiOperation(key, mapOf("topic" to topic, "message" to message))
            val receipt = domainService.openSupportRequest(order.order_handle, topic, message, operationId, "gui")
            acknowledgeGuiOperation(key, operationId)
            _uiState.value = _uiState.value.copy(selectedOrderSupport = database.foodSupportRequestDao().getForOrder(order.order_id))
            onFinished(receipt.status == "succeeded")
        }
    }

    fun prepareReorder(onFinished: (Boolean) -> Unit = {}) {
        val order = _uiState.value.selectedOrder ?: return onFinished(false)
        viewModelScope.launch {
            val key = "reorder:${order.order_handle}"
            val operationId = reserveGuiOperation(key, order.order_handle)
            val receipt = domainService.createReorderDraft(order.order_handle, operationId, "gui")
            acknowledgeGuiOperation(key, operationId)
            val draft = database.foodReorderDraftDao().getBySourceOrder(order.order_id)
            val draftItems = draft?.let { database.foodReorderDraftItemDao().getForDraft(it.draft_id) }.orEmpty()
            if (receipt.status == "succeeded" && draft?.status == "ready") {
                val menu = database.menuItemDao().getByRestaurant(order.restaurant_id).associateBy { it.item_id }
                val cart = draftItems.mapNotNull { item -> menu[item.menu_item_id]?.let { it to item.quantity } }
                _uiState.value = _uiState.value.copy(
                    selectedRestaurant = database.restaurantDao().getById(order.restaurant_id),
                    menuItems = menu.values.toList(),
                    cart = cart,
                    cartInstructions = draftItems.filter { it.special_instructions.isNotBlank() }.associate { it.menu_item_id to it.special_instructions },
                    checkoutDeliveryAddress = draft.delivery_address,
                    checkoutDeliveryInstructions = order.delivery_instructions,
                    checkoutError = "",
                )
                onFinished(true)
            } else {
                _uiState.value = _uiState.value.copy(checkoutError = draft?.conflict_summary ?: receipt.error)
                onFinished(false)
            }
        }
    }

    fun cancelSelectedOrder(onFinished: (Boolean) -> Unit = {}) {
        val order = _uiState.value.selectedOrder ?: return onFinished(false)
        viewModelScope.launch {
            val key = "cancel:${order.order_handle}:${order.resource_version}"
            val operationId = reserveGuiOperation(key, mapOf("handle" to order.order_handle, "version" to order.resource_version))
            val receipt = domainService.cancelOrder(order.order_handle, order.resource_version, operationId, "gui")
            acknowledgeGuiOperation(key, operationId)
            val fresh = database.orderDao().getById(order.order_id)
            _uiState.value = _uiState.value.copy(
                selectedOrder = fresh,
                orders = database.orderDao().getAll(),
            )
            onFinished(receipt.status == "succeeded")
        }
    }

    fun updateSelectedOrderAddress(address: String, onFinished: (Boolean) -> Unit = {}) {
        val order = _uiState.value.selectedOrder ?: return onFinished(false)
        viewModelScope.launch {
            val key = "address:${order.order_handle}:${order.resource_version}"
            val operationId = reserveGuiOperation(key, mapOf("handle" to order.order_handle, "version" to order.resource_version, "address" to address))
            val receipt = domainService.updateDeliveryAddress(order.order_handle, order.resource_version, address, operationId, "gui")
            acknowledgeGuiOperation(key, operationId)
            val fresh = database.orderDao().getById(order.order_id)
            _uiState.value = _uiState.value.copy(selectedOrder = fresh, orders = database.orderDao().getAll(),
                checkoutError = when (receipt.error) {
                    "unpaid_checkout_address_locked_cancel_and_reorder" -> "This unpaid checkout has fixed delivery details. Cancel the unpaid order and place it again to change its address."
                    "address_locked" -> "This order has started preparation and its delivery address can no longer be changed."
                    else -> receipt.error
                })
            onFinished(receipt.status == "succeeded")
        }
    }



    fun backToRestaurantList() {
        _uiState.value = _uiState.value.copy(
            selectedRestaurant = null,
            menuItems = emptyList(),
            cart = emptyList(),
        )
    }

    fun backToOrderList() {
        _uiState.value = _uiState.value.copy(
            selectedOrder = null,
            orderItems = emptyList(),
            selectedOrderMenuItems = emptyList(),
            selectedOrderRating = null,
            selectedOrderSupport = emptyList(),
            selectedDeliveryAssignment = null,
            selectedCourier = null,
            selectedDeliveryRoute = null,
            selectedLocationSamples = emptyList(),
        )
    }

    fun resetDatabase() {
        viewModelScope.launch {
            domainService.reset("manual_${System.currentTimeMillis()}")
            _uiState.value = FoodDeliveryUiState()
            refreshAll()
        }
    }

    private suspend fun refreshAll() {
        val stateBeforeRead = _uiState.value
        val selectedRestaurantId = stateBeforeRead.selectedRestaurant?.restaurant_id
        val selectedOrderId = stateBeforeRead.selectedOrder?.order_id
        val snapshot = database.withTransaction {
            val openRestaurants = database.restaurantDao().getAllOpen()
            val restaurantDirectory = database.restaurantDao().getAll()
            val selectedRestaurant = selectedRestaurantId?.let {
                database.restaurantDao().getById(it)
            }
            val selectedRestaurantMenuItems = selectedRestaurant?.let {
                database.menuItemDao().getByRestaurant(it.restaurant_id)
            }.orEmpty()
            val orders = database.orderDao().getAll()
            val merchantReviews = database.merchantReviewDao().getAll()
            val selectedOrder = selectedOrderId?.let { database.orderDao().getById(it) }
            val selectedOrderItems = selectedOrder?.let {
                database.orderItemDao().getByOrder(it.order_id)
            }.orEmpty()
            val selectedOrderMenuItems = selectedOrder?.let {
                database.menuItemDao().getByRestaurant(it.restaurant_id)
            }.orEmpty()
            val selectedOrderRating = selectedOrder?.let { database.foodRatingDao().getByOrder(it.order_id) }
            val selectedOrderSupport = selectedOrder?.let { database.foodSupportRequestDao().getForOrder(it.order_id) }.orEmpty()
            val selectedDeliveryAssignment = selectedOrder?.let {
                database.deliveryAssignmentDao().getByOrder(it.order_id)
            }
            val selectedCourier = selectedDeliveryAssignment?.let {
                database.deliveryCourierDao().getById(it.courier_id)
            }
            val selectedDeliveryRoute = selectedDeliveryAssignment?.let {
                database.deliveryRouteDao().getByAssignment(it.assignment_id)
            }
            val selectedLocationSamples = selectedDeliveryRoute?.let {
                database.deliveryLocationSampleDao().getForRoute(it.route_id)
            }.orEmpty()
            FoodDatabaseRefresh(
                openRestaurants,
                restaurantDirectory,
                selectedRestaurant,
                selectedRestaurantMenuItems,
                merchantReviews,
                orders,
                selectedOrder,
                selectedOrderItems,
                selectedOrderMenuItems,
                selectedOrderRating,
                selectedOrderSupport,
                selectedDeliveryAssignment,
                selectedCourier,
                selectedDeliveryRoute,
                selectedLocationSamples,
                database.menuItemDao().getAll(),
            )
        }
        val visibleRestaurants = when (_uiState.value.nearbyOnly) {
            false -> snapshot.openRestaurants
            true -> {
                val area = currentServiceArea()
                if (area.isBlank()) emptyList() else snapshot.openRestaurants.filter { restaurant ->
                    val serviceArea = normalizeServiceArea(restaurant.service_area)
                    serviceArea.isBlank() || serviceArea == "all" || serviceArea == area
                }
            }
        }
        _uiState.value = reconcileFoodDeliveryUiState(
            current = _uiState.value,
            observedSelectedRestaurantId = selectedRestaurantId,
            observedSelectedOrderId = selectedOrderId,
            visibleRestaurants = visibleRestaurants,
            restaurantDirectory = snapshot.restaurantDirectory,
            selectedRestaurant = snapshot.selectedRestaurant,
            selectedRestaurantMenuItems = snapshot.selectedRestaurantMenuItems,
            merchantReviews = snapshot.merchantReviews,
            searchMenuItems = snapshot.searchMenuItems,
            orders = snapshot.orders,
            selectedOrder = snapshot.selectedOrder,
            selectedOrderItems = snapshot.selectedOrderItems,
            selectedOrderMenuItems = snapshot.selectedOrderMenuItems,
            selectedOrderRating = snapshot.selectedOrderRating,
            selectedOrderSupport = snapshot.selectedOrderSupport,
            selectedDeliveryAssignment = snapshot.selectedDeliveryAssignment,
            selectedCourier = snapshot.selectedCourier,
            selectedDeliveryRoute = snapshot.selectedDeliveryRoute,
            selectedLocationSamples = snapshot.selectedLocationSamples,
        )
    }

    private data class FoodDatabaseRefresh(
        val openRestaurants: List<Restaurant>,
        val restaurantDirectory: List<Restaurant>,
        val selectedRestaurant: Restaurant?,
        val selectedRestaurantMenuItems: List<MenuItem>,
        val merchantReviews: List<MerchantReview>,
        val orders: List<Order>,
        val selectedOrder: Order?,
        val selectedOrderItems: List<OrderItem>,
        val selectedOrderMenuItems: List<MenuItem>,
        val selectedOrderRating: FoodRating?,
        val selectedOrderSupport: List<FoodSupportRequest>,
        val selectedDeliveryAssignment: DeliveryAssignment?,
        val selectedCourier: DeliveryCourier?,
        val selectedDeliveryRoute: DeliveryRoute?,
        val selectedLocationSamples: List<DeliveryLocationSample>,
        val searchMenuItems: List<MenuItem>,
    )

    private fun normalizeServiceArea(value: String): String =
        value.trim().lowercase().replace("-", "_").replace(" ", "_").let {
            when (it) {
                "home", "sf", "san_francisco", "downtown_sf", "downtownsf", "soma", "mission", "mission_district" -> "san_francisco"
                "la", "los_angeles", "losangeles" -> "los_angeles"
                "sh", "shanghai", "pudong", "lujiazui" -> "shanghai"
                else -> it
            }
        }

    private data class ServiceAreaProjection(
        val id: String,
        val latitude: Double,
        val longitude: Double,
    )

    private fun serviceAreaProjection(latitude: Double, longitude: Double): ServiceAreaProjection? {
        val candidates = listOf(
            ServiceAreaProjection(
                "shanghai", 31.2304, 121.4737,
            ),
            ServiceAreaProjection(
                "san_francisco", 37.7749, -122.4194,
            ),
            ServiceAreaProjection(
                "los_angeles", 34.0522, -118.2437,
            ),
        )
        val nearest = candidates.minByOrNull { candidate ->
            distanceKm(latitude, longitude, candidate.latitude, candidate.longitude)
        } ?: return null
        return nearest.takeIf {
            distanceKm(latitude, longitude, nearest.latitude, nearest.longitude) <= 100.0
        }
    }

    private fun distanceKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val radiusKm = 6_371.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
            sin(dLon / 2) * sin(dLon / 2)
        return radiusKm * 2 * atan2(sqrt(a), sqrt(1 - a))
    }
}
