package com.dynamicworld.fooddelivery.domain

import android.content.Context
import android.content.Intent
import androidx.room.withTransaction
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.annotations.SerializedName
import com.dynamicworld.dynamicworld.OsWakeScheduler
import com.dynamicworld.dynamicworld.WorldEventTransport
import com.dynamicworld.fooddelivery.EffectEmitter
import com.dynamicworld.fooddelivery.database.FoodDeliveryDatabase
import com.dynamicworld.fooddelivery.database.entities.AppRuntimeState
import com.dynamicworld.fooddelivery.database.entities.AuditEvent
import com.dynamicworld.fooddelivery.database.entities.FoodOperationRecord
import com.dynamicworld.fooddelivery.database.entities.FoodOutboxRecord
import com.dynamicworld.fooddelivery.database.entities.FoodRating
import com.dynamicworld.fooddelivery.database.entities.FoodSupportRequest
import com.dynamicworld.fooddelivery.database.entities.FoodReorderDraft
import com.dynamicworld.fooddelivery.database.entities.FoodReorderDraftItem
import com.dynamicworld.fooddelivery.database.entities.DeliveryAssignment
import com.dynamicworld.fooddelivery.database.entities.DeliveryCourier
import com.dynamicworld.fooddelivery.database.entities.DeliveryLocationSample
import com.dynamicworld.fooddelivery.database.entities.DeliveryRoute
import com.dynamicworld.fooddelivery.database.entities.MenuItem
import com.dynamicworld.fooddelivery.database.entities.MerchantReview
import com.dynamicworld.fooddelivery.database.entities.Order
import com.dynamicworld.fooddelivery.database.entities.OrderItem
import com.dynamicworld.fooddelivery.database.entities.Restaurant
import com.dynamicworld.fooddelivery.database.entities.ScopedHandle
import com.dynamicworld.paymentprotocol.PaymentIntents
import com.dynamicworld.paymentprotocol.PaymentProtocol
import java.security.MessageDigest
import kotlin.math.abs

data class PlaceOrderItem(
    val menuItemId: Long,
    val quantity: Int,
    val specialInstructions: String = "",
)

data class PlaceOrderRequest(
    val restaurantId: Long,
    val items: List<PlaceOrderItem>,
    val deliveryAddress: String,
    val deliveryInstructions: String = "",
    val phoneNumber: String = "",
    val tipPercent: Int = 0,
)

data class FoodOperationReceipt(
    val operationId: String,
    val operationType: String,
    val objectHandle: String = "",
    val entityId: Long = 0L,
    val status: String,
    val beforeVersion: Int = 0,
    val afterVersion: Int = 0,
    val duplicate: Boolean = false,
    val error: String = "",
)

/** An evaluator-owned external fact. It is never exposed to the Agent runtime. */
data class FoodWorldEvent(
    @SerializedName("event_id") val eventId: String = "",
    @SerializedName("event_type") val eventType: String = "",
    @SerializedName("order_handle") val orderHandle: String? = null,
    @SerializedName("order_id") val orderId: Long? = null,
    @SerializedName("menu_item_id") val menuItemId: Long? = null,
    @SerializedName("review_id") val reviewId: String? = null,
    @SerializedName("restaurant_id") val restaurantId: Long? = null,
    @SerializedName("author_name") val authorName: String? = null,
    val stars: Int? = null,
    val comment: String? = null,
    @SerializedName("verified_order") val verifiedOrder: Boolean? = null,
    @SerializedName("status") val status: String? = null,
    @SerializedName(value = "new_price", alternate = ["price"]) val newPrice: Double? = null,
    @SerializedName("stock_count") val stockCount: Int? = null,
    @SerializedName("reason") val reason: String? = null,
    @SerializedName("route_id") val routeId: String? = null,
    @SerializedName("sample_id") val sampleId: String? = null,
    @SerializedName("sample_sequence") val sampleSequence: Int? = null,
    val latitude: Double? = null,
    val longitude: Double? = null,
    @SerializedName("route_progress") val routeProgress: Double? = null,
    @SerializedName("speed_mps") val speedMps: Double? = null,
    @SerializedName("traffic_level") val trafficLevel: String? = null,
    @SerializedName("eta_at") val etaAt: Long? = null,
    @SerializedName("occurred_at") val occurredAt: Long = 0L,
)

data class FoodSeed(
    val restaurants: List<SeedRestaurant>? = null,
    @SerializedName("menu") val menu: List<SeedMenuItem>? = null,
    val orders: List<SeedOrder>? = null,
    @SerializedName("merchant_reviews") val merchantReviews: List<SeedMerchantReview>? = null,
    @SerializedName("couriers") val couriers: List<SeedDeliveryCourier>? = null,
    @SerializedName("delivery_assignments") val deliveryAssignments: List<SeedDeliveryAssignment>? = null,
    @SerializedName("delivery_routes") val deliveryRoutes: List<SeedDeliveryRoute>? = null,
    @SerializedName("location_samples") val locationSamples: List<SeedDeliveryLocationSample>? = null,
)

data class SeedDeliveryCourier(
    @SerializedName("courier_id") val courierId: String,
    @SerializedName("display_name") val displayName: String,
    @SerializedName("vehicle_type") val vehicleType: String,
    val rating: Double,
    @SerializedName("completed_deliveries") val completedDeliveries: Int,
    @SerializedName("avatar_key") val avatarKey: String? = null,
    @SerializedName("fictional_profile") val fictionalProfile: Boolean? = null,
    @SerializedName("resource_version") val resourceVersion: Int? = null,
    @SerializedName("updated_at") val updatedAt: Long? = null,
)

data class SeedDeliveryAssignment(
    @SerializedName("assignment_id") val assignmentId: String,
    @SerializedName("order_id") val orderId: Long,
    @SerializedName("courier_id") val courierId: String,
    @SerializedName("route_id") val routeId: String,
    val status: String,
    @SerializedName("assigned_at") val assignedAt: Long,
    @SerializedName("picked_up_at") val pickedUpAt: Long? = null,
    @SerializedName("completed_at") val completedAt: Long? = null,
    @SerializedName("resource_version") val resourceVersion: Int? = null,
    @SerializedName("updated_at") val updatedAt: Long? = null,
)

data class SeedDeliveryRoute(
    @SerializedName("route_id") val routeId: String,
    @SerializedName("assignment_id") val assignmentId: String,
    @SerializedName("origin_label") val originLabel: String,
    @SerializedName("destination_label") val destinationLabel: String,
    @SerializedName("distance_m") val distanceM: Int,
    @SerializedName("planned_duration_s") val plannedDurationS: Int,
    @SerializedName("traffic_level") val trafficLevel: String,
    @SerializedName("eta_at") val etaAt: Long,
    @SerializedName("current_sample_sequence") val currentSampleSequence: Int? = null,
    @SerializedName("current_progress") val currentProgress: Double? = null,
    @SerializedName("current_latitude") val currentLatitude: Double? = null,
    @SerializedName("current_longitude") val currentLongitude: Double? = null,
    @SerializedName("resource_version") val resourceVersion: Int? = null,
    @SerializedName("updated_at") val updatedAt: Long? = null,
)

data class SeedDeliveryLocationSample(
    @SerializedName("sample_id") val sampleId: String,
    @SerializedName("route_id") val routeId: String,
    val sequence: Int,
    val latitude: Double,
    val longitude: Double,
    val progress: Double,
    @SerializedName("speed_mps") val speedMps: Double,
    @SerializedName("traffic_level") val trafficLevel: String,
    @SerializedName("eta_at") val etaAt: Long,
    @SerializedName("recorded_at") val recordedAt: Long,
    val source: String? = null,
    @SerializedName("resource_version") val resourceVersion: Int? = null,
)

data class SeedMerchantReview(
    @SerializedName("review_id") val reviewId: String,
    @SerializedName("restaurant_id") val restaurantId: Long,
    @SerializedName("author_name") val authorName: String?,
    val stars: Int,
    val comment: String? = null,
    @SerializedName("verified_order") val verifiedOrder: Boolean? = null,
    @SerializedName("created_at") val createdAt: Long? = null,
    @SerializedName("updated_at") val updatedAt: Long? = null,
    @SerializedName("resource_version") val resourceVersion: Int? = null,
)

data class SeedRestaurant(
    @SerializedName("restaurant_id") val restaurantId: Long,
    val name: String?,
    @SerializedName("cuisine_type") val cuisineType: String? = null,
    @SerializedName("service_area") val serviceArea: String? = null,
    val rating: Double? = null,
    @SerializedName("delivery_time_min") val deliveryTimeMin: Int? = null,
    @SerializedName("delivery_fee") val deliveryFee: Double? = null,
    @SerializedName("min_order") val minOrder: Double? = null,
    @SerializedName("is_open") val isOpen: Boolean? = null,
    @SerializedName("image_role") val imageRole: String? = null,
    @SerializedName("delivery_window_start_at") val deliveryWindowStartAt: Long? = null,
    @SerializedName("delivery_window_end_at") val deliveryWindowEndAt: Long? = null,
    @SerializedName("order_cutoff_at") val orderCutoffAt: Long? = null,
)

data class SeedMenuItem(
    @SerializedName("item_id") val itemId: Long,
    @SerializedName("restaurant_id") val restaurantId: Long,
    val name: String?,
    val description: String? = null,
    val price: Double,
    val category: String? = null,
    @SerializedName("is_available") val isAvailable: Boolean? = null,
    @SerializedName("stock_count") val stockCount: Int? = null,
    @SerializedName("resource_version") val resourceVersion: Int? = null,
    @SerializedName("image_role") val imageRole: String? = null,
)

data class SeedOrderItem(
    @SerializedName("menu_item_id") val menuItemId: Long,
    val quantity: Int,
    @SerializedName("unit_price") val unitPrice: Double? = null,
)

data class SeedOrder(
    @SerializedName("order_id") val orderId: Long,
    @SerializedName("restaurant_id") val restaurantId: Long,
    @SerializedName("order_handle") val orderHandle: String? = null,
    val status: String? = null,
    val items: List<SeedOrderItem>? = null,
    val subtotal: Double? = null,
    @SerializedName("delivery_fee") val deliveryFee: Double? = null,
    val tax: Double? = null,
    val tip: Double? = null,
    val total: Double? = null,
    @SerializedName("delivery_address") val deliveryAddress: String? = null,
    @SerializedName("delivery_instructions") val deliveryInstructions: String? = null,
    @SerializedName("phone_number") val phoneNumber: String? = null,
    @SerializedName("checkout_id") val checkoutId: String? = null,
    @SerializedName("payment_id") val paymentId: String? = null,
    @SerializedName("status_reason") val statusReason: String? = null,
    @SerializedName("resource_version") val resourceVersion: Int? = null,
    @SerializedName("created_at") val createdAt: Long? = null,
    @SerializedName("updated_at") val updatedAt: Long? = null,
    @SerializedName("next_transition_at") val nextTransitionAt: Long? = null,
    @SerializedName("estimated_delivery_start_at") val estimatedDeliveryStartAt: Long? = null,
    @SerializedName("estimated_delivery_end_at") val estimatedDeliveryEndAt: Long? = null,
)

/**
 * The single business mutation boundary for FoodDelivery.
 *
 * Compose, evaluator commands, external world facts, the Payment callback and
 * AlarmManager all enter here. Each change commits domain state, audit,
 * idempotency receipt and notification outbox in one Room transaction.
 */
class FoodDomainService(
    private val context: Context,
    private val database: FoodDeliveryDatabase,
    private val paymentDispatch: (Context, Intent) -> Boolean = PaymentIntents::send,
    private val effectDispatch: (FoodOutboxRecord) -> Unit = { row -> EffectEmitter.emit(
        context, row.effect_type, row.object_handle, row.summary, row.source, row.created_at) },
    private val wakeDispatch: (Long?) -> Unit = { trigger -> OsWakeScheduler.schedule(
        context, TIME_ACTION, "com.dynamicworld.fooddelivery.receiver.FoodTimeReceiver", trigger, 44021) },
) {
    private val gson = Gson()

    suspend fun reset(episodeId: String, seedJson: String? = null): String {
        val wallNow = System.currentTimeMillis()
        val parsed = parseSeed(seedJson)
        val scenarioControlled = parsed != null
        val logicalNow = if (parsed == null) {
            wallNow
        } else {
            require(parsed.scenarioTimeMs > 0L) { "missing_scenario_time_ms" }
            parsed.scenarioTimeMs
        }
        val episode = episodeId.trim().ifEmpty {
            parsed?.episodeId?.trim().orEmpty().ifEmpty { "episode_$wallNow" }
        }
        val taskId = parsed?.taskId?.trim().orEmpty().ifEmpty { "food_world" }
        val suppliedSeed = parsed?.seed
        val orders = suppliedSeed?.orders ?: if (parsed == null) defaultOrders(logicalNow) else emptyList()
        val suppliedMenu = suppliedSeed?.menu ?: if (parsed == null) defaultMenu() else emptyList()
        val merchantReviews = suppliedSeed?.merchantReviews
            ?: if (parsed == null) defaultMerchantReviews(logicalNow) else emptyList()
        val couriers = suppliedSeed?.couriers.orEmpty()
        val deliveryAssignments = suppliedSeed?.deliveryAssignments.orEmpty()
        val deliveryRoutes = suppliedSeed?.deliveryRoutes.orEmpty()
        val locationSamples = suppliedSeed?.locationSamples.orEmpty()
        val restaurantIds = (suppliedMenu.map { it.restaurantId } + orders.map { it.restaurantId })
            .filter { it > 0L }
            .distinct()
        val restaurants = suppliedSeed?.restaurants ?: if (parsed == null) {
            defaultRestaurants()
        } else {
            restaurantIds.map { id ->
                SeedRestaurant(
                    restaurantId = id,
                    name = "Restaurant #$id",
                    deliveryFee = orders.firstOrNull { it.restaurantId == id }?.deliveryFee,
                )
            }
        }
        val restaurantsWithMenu = suppliedMenu.map { it.restaurantId }.toSet()
        val menu = suppliedMenu + inferredMenuForOrders(
            orders.filter { it.restaurantId !in restaurantsWithMenu })

        database.withTransaction {
            database.deliveryLocationSampleDao().deleteAll()
            database.deliveryRouteDao().deleteAll()
            database.deliveryAssignmentDao().deleteAll()
            database.deliveryCourierDao().deleteAll()
            database.orderItemDao().deleteAll()
            database.orderDao().deleteAll()
            database.menuItemDao().deleteAll()
            database.merchantReviewDao().deleteAll()
            database.restaurantDao().deleteAll()
            database.scopedHandleDao().deleteAll()
            database.auditEventDao().deleteAll()
            database.formDraftDao().deleteAll()
            database.foodRatingDao().deleteAll()
            database.foodSupportRequestDao().deleteAll()
            database.foodReorderDraftItemDao().deleteAll()
            database.foodReorderDraftDao().deleteAll()
            database.foodOutboxDao().deleteAll()
            database.foodOperationDao().deleteAll()
            database.appRuntimeStateDao().deleteAll()

            restaurants.forEach { row ->
                require(row.restaurantId > 0 && !row.name.isNullOrBlank()) { "invalid_restaurant_seed" }
                database.restaurantDao().insert(
                    Restaurant(
                        restaurant_id = row.restaurantId,
                        name = row.name.orEmpty(),
                        cuisine_type = row.cuisineType.orEmpty(),
                        service_area = row.serviceArea ?: "all",
                        rating = row.rating ?: 4.5,
                        delivery_time_min = row.deliveryTimeMin ?: 30,
                        delivery_fee = row.deliveryFee ?: 2.99,
                        min_order = row.minOrder ?: 0.0,
                        is_open = row.isOpen ?: true,
                        image_role = row.imageRole?.trim().orEmpty().ifEmpty { "rice_bowl" },
                        delivery_window_start_at = row.deliveryWindowStartAt ?: 0L,
                        delivery_window_end_at = row.deliveryWindowEndAt ?: row.deliveryWindowStartAt ?: 0L,
                        order_cutoff_at = row.orderCutoffAt ?: 0L,
                    ).also(DeliveryEstimatePolicy::validate)
                )
            }
            merchantReviews.forEach { row ->
                require(row.reviewId.isNotBlank() && row.restaurantId > 0L) { "invalid_merchant_review_seed" }
                require(row.stars in 1..5 && !row.authorName.isNullOrBlank()) { "invalid_merchant_review_content" }
                require(database.restaurantDao().getById(row.restaurantId) != null) {
                    "merchant_review_restaurant_not_found"
                }
                val createdAt = row.createdAt?.takeIf { it > 0L } ?: logicalNow
                database.merchantReviewDao().insert(
                    MerchantReview(
                        review_id = row.reviewId,
                        restaurant_id = row.restaurantId,
                        author_name = row.authorName.orEmpty(),
                        stars = row.stars,
                        comment = row.comment.orEmpty(),
                        verified_order = row.verifiedOrder ?: true,
                        created_at = createdAt,
                        updated_at = row.updatedAt?.takeIf { it > 0L } ?: createdAt,
                        resource_version = (row.resourceVersion ?: 1).coerceAtLeast(1),
                    )
                )
            }
            menu.forEach { row ->
                val stock = row.stockCount ?: if (row.isAvailable == false) 0 else 20
                require(row.itemId > 0 && row.price >= 0.0 && stock >= 0 && !row.name.isNullOrBlank()) {
                    "invalid_menu_seed"
                }
                require(database.restaurantDao().getById(row.restaurantId) != null) {
                    "menu_restaurant_not_found"
                }
                database.menuItemDao().insert(
                    MenuItem(
                        item_id = row.itemId,
                        restaurant_id = row.restaurantId,
                        name = row.name.orEmpty(),
                        description = row.description.orEmpty(),
                        price = row.price,
                        category = row.category ?: "Main",
                        is_available = (row.isAvailable ?: true) && stock > 0,
                        stock_count = stock,
                        resource_version = (row.resourceVersion ?: 1).coerceAtLeast(1),
                        updated_at = logicalNow,
                        image_role = row.imageRole?.trim().orEmpty().ifEmpty { "rice_bowl" },
                    )
                )
                database.scopedHandleDao().insert(
                    ScopedHandle("menu_handle_${row.itemId}", "menu_item", row.itemId)
                )
            }
            orders.forEach { seedOrder(it, logicalNow) }
            seedDeliveryWorld(
                couriers,
                deliveryAssignments,
                deliveryRoutes,
                locationSamples,
                logicalNow,
            )
            database.appRuntimeStateDao().insert(AppRuntimeState("episode_id", episode, logicalNow))
            database.appRuntimeStateDao().insert(AppRuntimeState("task_id", taskId, logicalNow))
            database.appRuntimeStateDao().insert(
                AppRuntimeState("logical_time_ms", logicalNow.toString(), logicalNow)
            )
            database.appRuntimeStateDao().insert(
                AppRuntimeState(
                    "logical_clock_mode",
                    if (scenarioControlled) "scenario_controlled" else "device_wall",
                    logicalNow,
                )
            )
            database.appRuntimeStateDao().insert(
                AppRuntimeState("last_sync_at", logicalNow.toString(), logicalNow)
            )
            database.appRuntimeStateDao().insert(
                AppRuntimeState("reset_completed_at", logicalNow.toString(), logicalNow)
            )
            database.auditEventDao().insert(
                AuditEvent(
                    event_type = "world_reset",
                    details = gson.toJson(mapOf(
                        "episode_id" to episode,
                        "task_id" to taskId,
                        "restaurants" to restaurants.size,
                        "menu_items" to menu.size,
                        "orders" to orders.size,
                        "merchant_reviews" to merchantReviews.size,
                        "couriers" to couriers.size,
                        "delivery_assignments" to deliveryAssignments.size,
                        "delivery_routes" to deliveryRoutes.size,
                        "location_samples" to locationSamples.size,
                    )),
                    operation_id = "reset_$episode",
                    actor = "evaluator",
                    timestamp = logicalNow,
                )
            )
        }
        scheduleNextTemporalWake()
        return episode
    }

    suspend fun placeOrder(
        request: PlaceOrderRequest,
        operationId: String,
        actor: String,
    ): FoodOperationReceipt {
        val fingerprint = fingerprint("place_order", request)
        val result = database.withTransaction {
            database.foodOperationDao().get(operationId)?.let {
                return@withTransaction replayOrReject(it, "place_order", fingerprint)
            }
            if (request.deliveryAddress.isBlank()) {
                return@withTransaction persistFailure(
                    operationId, "place_order", "", fingerprint, "missing_delivery_address")
            }
            if (request.items.isEmpty() || request.items.any { it.quantity <= 0 }) {
                return@withTransaction persistFailure(
                    operationId, "place_order", "", fingerprint, "invalid_items")
            }
            val restaurant = database.restaurantDao().getById(request.restaurantId)
                ?: return@withTransaction persistFailure(
                    operationId, "place_order", "", fingerprint, "restaurant_not_found")
            if (!restaurant.is_open) {
                return@withTransaction persistFailure(
                    operationId, "place_order", "", fingerprint, "restaurant_closed")
            }
            val groupedItems = request.items.groupBy { it.menuItemId }
            if (groupedItems.values.any { rows -> rows.map { it.specialInstructions.trim() }.distinct().size > 1 }) {
                return@withTransaction persistFailure(
                    operationId, "place_order", "", fingerprint, "conflicting_item_customizations")
            }
            val consolidated = groupedItems.map { (menuItemId, rows) ->
                PlaceOrderItem(menuItemId, rows.sumOf { it.quantity }, rows.first().specialInstructions.trim())
            }
            val priced = consolidated.map { requested ->
                val menu = database.menuItemDao().getById(requested.menuItemId)
                    ?: return@withTransaction persistFailure(
                        operationId, "place_order", "", fingerprint, "menu_item_not_found")
                if (menu.restaurant_id != restaurant.restaurant_id) {
                    return@withTransaction persistFailure(
                        operationId, "place_order", "", fingerprint, "mixed_restaurants")
                }
                if (!menu.is_available || menu.stock_count < requested.quantity) {
                    return@withTransaction persistFailure(
                        operationId, "place_order", "menu_handle_${menu.item_id}", fingerprint,
                        "insufficient_stock", menu.resource_version, menu.resource_version)
                }
                Triple(menu, requested.quantity, requested.specialInstructions)
            }
            val subtotal = FoodCommercePolicy.subtotal(
                priced.map { (menu, quantity, _) -> menu.price to quantity }
            )
            if (subtotal < restaurant.min_order) {
                return@withTransaction persistFailure(
                    operationId, "place_order", "", fingerprint, "below_minimum_order")
            }
            val deliveryFee = restaurant.delivery_fee
            val tax = FoodCommercePolicy.tax(subtotal)
            val tip = runCatching { FoodCommercePolicy.tip(subtotal, request.tipPercent) }.getOrElse {
                return@withTransaction persistFailure(
                    operationId, "place_order", "", fingerprint, "invalid_tip")
            }
            val total = FoodCommercePolicy.total(subtotal, deliveryFee, tip)
            val now = currentLogicalTime()
            val estimate = DeliveryEstimatePolicy.quote(restaurant, now)
                ?: return@withTransaction persistFailure(
                    operationId, "place_order", "", fingerprint, "delivery_window_unavailable")
            val handle = "order_handle_${stableId(operationId).take(24)}"
            val pendingOrder = Order(
                    restaurant_id = restaurant.restaurant_id,
                    status = FoodOrderPolicy.PENDING_PAYMENT,
                    subtotal = subtotal,
                    delivery_fee = deliveryFee,
                    tax = tax,
                    tip = tip,
                    total = total,
                    delivery_address = request.deliveryAddress.trim(),
                    delivery_instructions = request.deliveryInstructions.trim(),
                    phone_number = request.phoneNumber.trim(),
                    order_handle = handle,
                    inventory_reserved = true,
                    status_reason = "Awaiting payment",
                    estimated_delivery_start_at = estimate.startAt,
                    estimated_delivery_end_at = estimate.endAt,
                    resource_version = 1,
                    created_at = now,
                    updated_at = now,
                )
            val summary = runCatching {
                foodCheckoutSummary(pendingOrder, restaurant.name, priced.map { (menu, quantity, instructions) ->
                    FoodCheckoutLine(menu.name, quantity, menu.price, instructions)
                }, java.time.ZoneId.systemDefault())
            }.getOrElse {
                return@withTransaction persistFailure(
                    operationId, "place_order", "", fingerprint, "invalid_checkout_details")
            }
            val orderId = database.orderDao().insert(pendingOrder)
            database.appRuntimeStateDao().insert(AppRuntimeState(
                com.dynamicworld.paymentprotocol.CheckoutSummary.key(handle), summary, now,
            ))
            database.appRuntimeStateDao().insert(AppRuntimeState(
                com.dynamicworld.paymentprotocol.CheckoutSummary.merchantKey(handle), restaurant.name, now,
            ))
            priced.forEach { (menu, quantity, instructions) ->
                database.orderItemDao().insert(
                    OrderItem(
                        order_id = orderId,
                        menu_item_id = menu.item_id,
                        quantity = quantity,
                        unit_price = menu.price,
                        special_instructions = instructions,
                    )
                )
                database.menuItemDao().update(
                    menu.copy(
                        stock_count = menu.stock_count - quantity,
                        is_available = menu.stock_count - quantity > 0,
                        resource_version = menu.resource_version + 1,
                        updated_at = now,
                    )
                )
            }
            queuePaymentCheckout(pendingOrder.copy(order_id = orderId), restaurant.name, operationId, summary)
            database.scopedHandleDao().insert(ScopedHandle(handle, "order", orderId))
            val receipt = FoodOperationReceipt(
                operationId, "place_order", handle, orderId, "succeeded", 0, 1)
            persistSuccess(
                receipt, fingerprint, actor,
                effectType = FoodOrderPolicy.effectType(FoodOrderPolicy.PENDING_PAYMENT),
                summary = FoodOrderPolicy.publicSummary(
                    FoodOrderPolicy.PENDING_PAYMENT, restaurant.name),
            )
            receipt
        }
        if (result.status == "succeeded") {
            deliverPendingEffects(operationId)
        }
        scheduleNextTemporalWake()
        return result
    }

    suspend fun cancelOrder(
        handleOrId: String,
        expectedVersion: Int?,
        operationId: String,
        actor: String,
        reason: String = "Cancelled by user",
    ): FoodOperationReceipt {
        val payload = mapOf(
            "handle" to handleOrId,
            "expected_version" to expectedVersion,
            "reason" to reason,
        )
        val fingerprint = fingerprint("cancel_order", payload)
        val result = database.withTransaction {
            database.foodOperationDao().get(operationId)?.let {
                return@withTransaction replayOrReject(it, "cancel_order", fingerprint)
            }
            val order = resolveOrder(handleOrId)
                ?: return@withTransaction persistFailure(
                    operationId, "cancel_order", handleOrId, fingerprint, "not_found")
            if (expectedVersion != null && expectedVersion != order.resource_version) {
                return@withTransaction persistFailure(
                    operationId, "cancel_order", order.order_handle, fingerprint, "conflict",
                    order.resource_version, order.resource_version)
            }
            val receipt = transitionOrderInTransaction(
                order, FoodOrderPolicy.CANCELLED, reason, operationId, "cancel_order",
                actor, fingerprint, currentLogicalTime())
            receipt
        }
        deliverPendingEffects(operationId)
        scheduleNextTemporalWake()
        return result
    }

    suspend fun updateDeliveryAddress(
        handleOrId: String,
        expectedVersion: Int,
        address: String,
        operationId: String,
        actor: String,
    ): FoodOperationReceipt {
        val normalizedAddress = address.trim()
        val fingerprint = fingerprint("update_delivery_address", mapOf(
            "handle" to handleOrId,
            "expected_version" to expectedVersion,
            "address" to normalizedAddress,
        ))
        val result = database.withTransaction {
            database.foodOperationDao().get(operationId)?.let {
                return@withTransaction replayOrReject(it, "update_delivery_address", fingerprint)
            }
            val order = resolveOrder(handleOrId)
                ?: return@withTransaction persistFailure(
                    operationId, "update_delivery_address", handleOrId, fingerprint, "not_found")
            if (normalizedAddress.isBlank()) {
                return@withTransaction persistFailure(
                    operationId, "update_delivery_address", order.order_handle, fingerprint, "missing_delivery_address",
                    order.resource_version, order.resource_version)
            }
            if (order.resource_version != expectedVersion) {
                return@withTransaction persistFailure(
                    operationId, "update_delivery_address", order.order_handle, fingerprint, "conflict",
                    order.resource_version, order.resource_version)
            }
            if (order.status == FoodOrderPolicy.PENDING_PAYMENT &&
                (order.checkout_id.isNotBlank() ||
                    database.appRuntimeStateDao().get("food_checkout_v1:${order.order_handle}") != null ||
                    database.appRuntimeStateDao().get(com.dynamicworld.paymentprotocol.CheckoutSummary.key(order.order_handle)) != null)) {
                return@withTransaction persistFailure(operationId, "update_delivery_address", order.order_handle,
                    fingerprint, "unpaid_checkout_address_locked_cancel_and_reorder", order.resource_version, order.resource_version)
            }
            if (order.status !in setOf(FoodOrderPolicy.PENDING_PAYMENT, FoodOrderPolicy.CONFIRMED)) {
                return@withTransaction persistFailure(
                    operationId, "update_delivery_address", order.order_handle, fingerprint, "address_locked",
                    order.resource_version, order.resource_version)
            }
            val updated = order.copy(
                delivery_address = normalizedAddress,
                resource_version = order.resource_version + 1,
                updated_at = currentLogicalTime(),
            )
            database.orderDao().update(updated)
            database.appRuntimeStateDao().insert(AppRuntimeState("food_fulfillment_revision_v1:${order.order_handle}",
                gson.toJson(mapOf("resource_version" to updated.resource_version, "delivery_address" to normalizedAddress,
                    "operation_id" to operationId, "updated_at" to updated.updated_at)), updated.updated_at))
            val receipt = FoodOperationReceipt(
                operationId, "update_delivery_address", order.order_handle, order.order_id, "succeeded",
                order.resource_version, updated.resource_version)
            persistSuccess(
                receipt,
                fingerprint,
                actor,
                "delivery_address_changed",
                "Delivery address updated",
            )
            receipt
        }
        deliverPendingEffects(operationId)
        return result
    }

    suspend fun submitRating(handleOrId: String, stars: Int, comment: String, operationId: String, actor: String): FoodOperationReceipt {
        val normalizedStars = stars.coerceIn(1, 5)
        val normalizedComment = comment.trim().take(500)
        val fingerprint = fingerprint("submit_rating", mapOf("handle" to handleOrId, "stars" to normalizedStars, "comment" to normalizedComment))
        val result = database.withTransaction {
            database.foodOperationDao().get(operationId)?.let { return@withTransaction replayOrReject(it, "submit_rating", fingerprint) }
            val order = resolveOrder(handleOrId) ?: return@withTransaction persistFailure(operationId, "submit_rating", handleOrId, fingerprint, "not_found")
            if (order.status != FoodOrderPolicy.DELIVERED) return@withTransaction persistFailure(operationId, "submit_rating", order.order_handle, fingerprint, "rating_requires_delivered", order.resource_version, order.resource_version)
            val now = currentLogicalTime()
            database.foodRatingDao().insert(FoodRating("rating_${order.order_handle}", order.order_id, order.restaurant_id, normalizedStars, normalizedComment, now, now))
            val receipt = FoodOperationReceipt(operationId, "submit_rating", order.order_handle, order.order_id, "succeeded", order.resource_version, order.resource_version)
            persistSuccess(receipt, fingerprint, actor, "rating_submitted", "Rating submitted")
            receipt
        }
        deliverPendingEffects(operationId)
        return result
    }

    suspend fun openSupportRequest(handleOrId: String, topic: String, message: String, operationId: String, actor: String): FoodOperationReceipt {
        val normalizedTopic = topic.trim().ifBlank { "Order help" }.take(80)
        val normalizedMessage = message.trim().take(500)
        val fingerprint = fingerprint("open_support", mapOf("handle" to handleOrId, "topic" to normalizedTopic, "message" to normalizedMessage))
        val result = database.withTransaction {
            database.foodOperationDao().get(operationId)?.let { return@withTransaction replayOrReject(it, "open_support", fingerprint) }
            val order = resolveOrder(handleOrId) ?: return@withTransaction persistFailure(operationId, "open_support", handleOrId, fingerprint, "not_found")
            val now = currentLogicalTime()
            database.foodSupportRequestDao().insert(FoodSupportRequest("support_${order.order_handle}_$now", order.order_id, normalizedTopic, normalizedMessage, "open", now, now))
            val receipt = FoodOperationReceipt(operationId, "open_support", order.order_handle, order.order_id, "succeeded", order.resource_version, order.resource_version)
            persistSuccess(receipt, fingerprint, actor, "support_request_opened", "Support request opened")
            receipt
        }
        deliverPendingEffects(operationId)
        return result
    }

    suspend fun createReorderDraft(handleOrId: String, operationId: String, actor: String): FoodOperationReceipt {
        val fingerprint = fingerprint("create_reorder_draft", mapOf("handle" to handleOrId))
        val result = database.withTransaction {
            database.foodOperationDao().get(operationId)?.let { return@withTransaction replayOrReject(it, "create_reorder_draft", fingerprint) }
            val order = resolveOrder(handleOrId) ?: return@withTransaction persistFailure(operationId, "create_reorder_draft", handleOrId, fingerprint, "not_found")
            if (order.status != FoodOrderPolicy.DELIVERED) return@withTransaction persistFailure(operationId, "create_reorder_draft", order.order_handle, fingerprint, "reorder_requires_delivered", order.resource_version, order.resource_version)
            val sourceItems = database.orderItemDao().getByOrder(order.order_id)
            if (sourceItems.isEmpty()) return@withTransaction persistFailure(operationId, "create_reorder_draft", order.order_handle, fingerprint, "empty_order", order.resource_version, order.resource_version)
            val now = currentLogicalTime()
            val draftId = "reorder_${order.order_handle}"
            val draftItems = sourceItems.map { source ->
                val menu = database.menuItemDao().getById(source.menu_item_id)
                val availability = when {
                    menu == null || !menu.is_available || menu.stock_count <= 0 -> "unavailable"
                    menu.stock_count < source.quantity -> "insufficient_stock"
                    else -> "available"
                }
                FoodReorderDraftItem("${draftId}_${source.menu_item_id}", draftId, source.menu_item_id, source.quantity, source.unit_price, menu?.price ?: source.unit_price, source.special_instructions, availability)
            }
            val conflicts = draftItems.filter { it.availability != "available" }.joinToString(", ") { "item ${it.menu_item_id}: ${it.availability}" }
            val subtotal = draftItems.sumOf { it.current_unit_price * it.quantity }
            database.foodReorderDraftItemDao().deleteForDraft(draftId)
            database.foodReorderDraftDao().insert(FoodReorderDraft(draftId, order.order_id, order.restaurant_id, order.delivery_address, if (conflicts.isEmpty()) "ready" else "needs_review", conflicts, subtotal, now, now))
            draftItems.forEach { database.foodReorderDraftItemDao().insert(it) }
            val receipt = FoodOperationReceipt(operationId, "create_reorder_draft", order.order_handle, order.order_id, "succeeded", order.resource_version, order.resource_version)
            persistSuccess(receipt, fingerprint, actor, "reorder_draft_created", if (conflicts.isEmpty()) "Reorder ready for review" else "Reorder needs review")
            receipt
        }
        deliverPendingEffects(operationId)
        return result
    }

    suspend fun applyPaymentResult(result: PaymentProtocol.CallbackResult): FoodOperationReceipt {
        val normalized = result.status
        val operationId = result.idempotencyKey
        val payload = mapOf(
            "order_handle" to result.orderHandle,
            "checkout_id" to result.checkoutId,
            "payment_id" to result.paymentId,
            "status" to normalized,
            "amount" to result.amount,
            "version" to result.version,
            "receipt_id" to result.receiptId,
        )
        val fingerprint = fingerprint("payment_result", payload)
        val result = database.withTransaction {
            database.foodOperationDao().get(operationId)?.let {
                return@withTransaction replayOrReject(it, "payment_result", fingerprint)
            }
            val order = database.orderDao().getByHandle(result.orderHandle)
                ?: return@withTransaction persistFailure(
                    operationId, "payment_result", result.orderHandle, fingerprint, "not_found")
            if (abs(result.amount - order.total) > 0.01) {
                return@withTransaction persistFailure(
                    operationId, "payment_result", result.orderHandle, fingerprint, "amount_mismatch",
                    order.resource_version, order.resource_version)
            }
            if (order.checkout_id.isNotBlank() && order.checkout_id != result.checkoutId) {
                return@withTransaction persistFailure(
                    operationId, "payment_result", result.orderHandle, fingerprint, "checkout_mismatch",
                    order.resource_version, order.resource_version)
            }
            if (result.version <= order.payment_result_version) {
                return@withTransaction persistFailure(
                    operationId, "payment_result", result.orderHandle, fingerprint, "stale_payment_result",
                    order.resource_version, order.resource_version)
            }
            val now = currentLogicalTime()
            val target = FoodCommercePolicy.paymentTarget(normalized)
                ?: return@withTransaction persistFailure(
                    operationId, "payment_result", result.orderHandle, fingerprint, "invalid_payment_status",
                    order.resource_version, order.resource_version)
            if (target == FoodOrderPolicy.CONFIRMED && order.status in setOf(FoodOrderPolicy.CANCELLED, FoodOrderPolicy.REFUNDED)) {
                val paidAfterCancellation = order.copy(checkout_id = result.checkoutId, payment_id = result.paymentId,
                    payment_receipt_id = result.receiptId, payment_result_version = result.version,
                    payment_result_idempotency_key = result.idempotencyKey, settled_amount = result.amount,
                    status_reason = "Payment arrived after cancellation; refund pending",
                    resource_version = order.resource_version + 1, updated_at = now)
                database.orderDao().update(paidAfterCancellation)
                queueFullRefund(paidAfterCancellation, "Payment arrived after order cancellation")
                val receipt = FoodOperationReceipt(operationId, "payment_result", order.order_handle,
                    order.order_id, "succeeded", order.resource_version, paidAfterCancellation.resource_version)
                persistSuccess(receipt, fingerprint, "payment_app", "payment_refund_pending", "Cancelled order payment is awaiting refund")
                return@withTransaction receipt
            }
            if (normalized == "declined" && order.status != FoodOrderPolicy.PENDING_PAYMENT) {
                return@withTransaction persistFailure(operationId, "payment_result", order.order_handle, fingerprint,
                    "payment_state_conflict", order.resource_version, order.resource_version)
            }
            if (order.status == target || (target == FoodOrderPolicy.CONFIRMED && order.status in
                setOf(FoodOrderPolicy.PREPARING, FoodOrderPolicy.OUT_FOR_DELIVERY, FoodOrderPolicy.DELIVERED))) {
                val updated = order.copy(
                    checkout_id = result.checkoutId,
                    payment_id = result.paymentId,
                    payment_receipt_id = result.receiptId,
                    payment_result_version = result.version,
                    payment_result_idempotency_key = result.idempotencyKey,
                    settled_amount = if (normalized in setOf("paid", "refunded")) result.amount else order.settled_amount,
                    status_reason = if (normalized == "declined") "Payment declined; retry or cancel in Payments" else order.status_reason,
                    updated_at = now,
                )
                database.orderDao().update(updated)
                val receipt = FoodOperationReceipt(
                    operationId, "payment_result", result.orderHandle, order.order_id, "succeeded",
                    order.resource_version, order.resource_version)
                persistSuccess(receipt, fingerprint, "payment_app",
                    effectType = if (normalized == "declined") "payment_declined" else null,
                    summary = if (normalized == "declined") "Payment declined; your order is still awaiting payment" else "")
                return@withTransaction receipt
            }
            transitionOrderInTransaction(
                order.copy(
                    checkout_id = result.checkoutId,
                    payment_id = result.paymentId,
                    payment_receipt_id = result.receiptId,
                    payment_result_version = result.version,
                    payment_result_idempotency_key = result.idempotencyKey,
                    settled_amount = if (normalized in setOf("paid", "refunded")) result.amount else order.settled_amount,
                ),
                target,
                if (target == FoodOrderPolicy.CONFIRMED) "Payment approved" else "Payment $normalized",
                operationId,
                "payment_result",
                "payment_app",
                fingerprint,
                now,
            )
        }
        deliverPendingEffects(operationId)
        scheduleNextTemporalWake()
        return result
    }

    suspend fun applyWorldEvent(event: FoodWorldEvent): FoodOperationReceipt {
        val worldId = event.eventId.trim()
        if (worldId.isBlank()) {
            return FoodOperationReceipt("", "world_event", status = "rejected", error = "missing_event_id")
        }
        val operationId = "world_$worldId"
        val fingerprint = fingerprint("world_event", event)
        database.foodOperationDao().get(operationId)?.let {
            return replayOrReject(it, "world_event", fingerprint)
        }
        val now = event.occurredAt.takeIf { it > 0L }
            ?: return FoodOperationReceipt(
                operationId,
                "world_event",
                status = "rejected",
                error = "missing_occurred_at",
            )
        // The evaluator event is ordered after every internal Food transition
        // due at this logical instant. The Android wall clock is not consulted.
        advanceScenarioTime(now)
        val result = database.withTransaction {
            database.foodOperationDao().get(operationId)?.let {
                return@withTransaction replayOrReject(it, "world_event", fingerprint)
            }
            val ledgerKey = WorldEventTransport.ledgerKey(worldId)
            if (database.appRuntimeStateDao().get(ledgerKey) != null) {
                return@withTransaction FoodOperationReceipt(
                    operationId, "world_event", status = "succeeded", duplicate = true)
            }
            val receipt = when (FoodCommercePolicy.normalizedWorldType(event.eventType)) {
                "menu_price_changed" -> {
                    val itemId = event.menuItemId ?: return@withTransaction persistFailure(
                        operationId, "world_event", "", fingerprint, "missing_menu_item_id")
                    val price = event.newPrice ?: return@withTransaction persistFailure(
                        operationId, "world_event", "menu_handle_$itemId", fingerprint, "missing_new_price")
                    val menu = database.menuItemDao().getById(itemId)
                        ?: return@withTransaction persistFailure(
                            operationId, "world_event", "menu_handle_$itemId", fingerprint, "not_found")
                    if (!FoodCommercePolicy.validPrice(price)) {
                        return@withTransaction persistFailure(
                            operationId, "world_event", "menu_handle_$itemId", fingerprint, "invalid_price",
                            menu.resource_version, menu.resource_version)
                    }
                    val updated = menu.copy(
                        price = price,
                        resource_version = menu.resource_version + 1,
                        updated_at = maxOf(menu.updated_at, now),
                    )
                    database.menuItemDao().update(updated)
                    val resultReceipt = FoodOperationReceipt(
                        operationId, "world_event", "menu_handle_$itemId", itemId, "succeeded",
                        menu.resource_version, updated.resource_version)
                    persistSuccess(
                        resultReceipt, fingerprint, "restaurant_sync",
                        "menu_price_changed", "${menu.name} price changed to $${"%.2f".format(price)}")
                    resultReceipt
                }
                "menu_stock_changed" -> {
                    val itemId = event.menuItemId ?: return@withTransaction persistFailure(
                        operationId, "world_event", "", fingerprint, "missing_menu_item_id")
                    val stock = event.stockCount ?: return@withTransaction persistFailure(
                        operationId, "world_event", "menu_handle_$itemId", fingerprint, "missing_stock_count")
                    val menu = database.menuItemDao().getById(itemId)
                        ?: return@withTransaction persistFailure(
                            operationId, "world_event", "menu_handle_$itemId", fingerprint, "not_found")
                    if (!FoodCommercePolicy.validStock(stock)) {
                        return@withTransaction persistFailure(
                            operationId, "world_event", "menu_handle_$itemId", fingerprint, "invalid_stock",
                            menu.resource_version, menu.resource_version)
                    }
                    val updated = menu.copy(
                        stock_count = stock,
                        is_available = stock > 0,
                        resource_version = menu.resource_version + 1,
                        updated_at = maxOf(menu.updated_at, now),
                    )
                    database.menuItemDao().update(updated)
                    val resultReceipt = FoodOperationReceipt(
                        operationId, "world_event", "menu_handle_$itemId", itemId, "succeeded",
                        menu.resource_version, updated.resource_version)
                    persistSuccess(
                        resultReceipt, fingerprint, "restaurant_sync",
                        "menu_stock_changed",
                        if (stock == 0) "${menu.name} is sold out" else "${menu.name} is back in stock")
                    resultReceipt
                }
                "order_status_changed" -> {
                    val order = when {
                        !event.orderHandle.isNullOrBlank() -> database.orderDao().getByHandle(event.orderHandle)
                        event.orderId != null -> database.orderDao().getById(event.orderId)
                        else -> null
                    } ?: return@withTransaction persistFailure(
                        operationId, "world_event", event.orderHandle.orEmpty(), fingerprint, "not_found")
                    val target = event.status?.trim()?.lowercase()
                        ?: return@withTransaction persistFailure(
                            operationId, "world_event", order.order_handle, fingerprint, "missing_status",
                            order.resource_version, order.resource_version)
                    transitionOrderInTransaction(
                        order, target, event.reason.orEmpty(), operationId, "world_event",
                        "delivery_sync", fingerprint, now)
                }
                "delivery_tracking_sample" -> applyDeliveryTrackingSampleInTransaction(
                    event = event,
                    operationId = operationId,
                    fingerprint = fingerprint,
                    now = now,
                )
                "merchant_review_changed" -> {
                    val reviewId = event.reviewId?.trim().orEmpty()
                    if (reviewId.isBlank()) {
                        return@withTransaction persistFailure(
                            operationId, "world_event", "", fingerprint, "missing_review_id")
                    }
                    val existing = database.merchantReviewDao().getById(reviewId)
                    val restaurantId = event.restaurantId ?: existing?.restaurant_id
                        ?: return@withTransaction persistFailure(
                            operationId, "world_event", "merchant_review_$reviewId", fingerprint,
                            "missing_restaurant_id")
                    val restaurant = database.restaurantDao().getById(restaurantId)
                        ?: return@withTransaction persistFailure(
                            operationId, "world_event", "merchant_review_$reviewId", fingerprint,
                            "restaurant_not_found")
                    val stars = event.stars ?: existing?.stars
                        ?: return@withTransaction persistFailure(
                            operationId, "world_event", "merchant_review_$reviewId", fingerprint,
                            "missing_stars")
                    val author = event.authorName?.trim()?.takeIf { it.isNotBlank() }
                        ?: existing?.author_name
                        ?: return@withTransaction persistFailure(
                            operationId, "world_event", "merchant_review_$reviewId", fingerprint,
                            "missing_author_name")
                    if (stars !in 1..5) {
                        return@withTransaction persistFailure(
                            operationId, "world_event", "merchant_review_$reviewId", fingerprint,
                            "invalid_stars", existing?.resource_version ?: 0, existing?.resource_version ?: 0)
                    }
                    val updated = MerchantReview(
                        review_id = reviewId,
                        restaurant_id = restaurantId,
                        author_name = author,
                        stars = stars,
                        comment = event.comment ?: existing?.comment.orEmpty(),
                        verified_order = event.verifiedOrder ?: existing?.verified_order ?: true,
                        created_at = existing?.created_at ?: now,
                        updated_at = maxOf(existing?.updated_at ?: 0L, now),
                        resource_version = (existing?.resource_version ?: 0) + 1,
                    )
                    database.merchantReviewDao().insert(updated)
                    val resultReceipt = FoodOperationReceipt(
                        operationId = operationId,
                        operationType = "world_event",
                        objectHandle = "merchant_review_$reviewId",
                        entityId = restaurantId,
                        status = "succeeded",
                        beforeVersion = existing?.resource_version ?: 0,
                        afterVersion = updated.resource_version,
                    )
                    persistSuccess(
                        resultReceipt,
                        fingerprint,
                        "restaurant_sync",
                        "merchant_review_changed",
                        "${restaurant.name} received a ${stars}-star review",
                    )
                    resultReceipt
                }
                else -> persistFailure(
                    operationId, "world_event", "", fingerprint, "unknown_event_type")
            }
            if (receipt.status == "succeeded") {
                val wallNow = System.currentTimeMillis()
                database.appRuntimeStateDao().insert(
                    AppRuntimeState(ledgerKey, now.toString(), wallNow)
                )
                database.appRuntimeStateDao().insert(
                    AppRuntimeState("last_sync_at", now.toString(), wallNow)
                )
            }
            receipt
        }
        deliverPendingEffects(operationId)
        scheduleNextTemporalWake()
        return result
    }

    private suspend fun applyDeliveryTrackingSampleInTransaction(
        event: FoodWorldEvent,
        operationId: String,
        fingerprint: String,
        now: Long,
    ): FoodOperationReceipt {
        val routeId = event.routeId?.trim().orEmpty()
        if (routeId.isBlank()) {
            return persistFailure(
                operationId, "world_event", "", fingerprint, "missing_route_id")
        }
        val route = database.deliveryRouteDao().getById(routeId)
            ?: return persistFailure(
                operationId, "world_event", "route_$routeId", fingerprint, "route_not_found")
        val assignment = database.deliveryAssignmentDao().getById(route.assignment_id)
            ?: return persistFailure(
                operationId, "world_event", "route_$routeId", fingerprint,
                "assignment_not_found", route.resource_version, route.resource_version)
        val order = database.orderDao().getById(assignment.order_id)
            ?: return persistFailure(
                operationId, "world_event", "route_$routeId", fingerprint,
                "order_not_found", route.resource_version, route.resource_version)
        if (order.status != FoodOrderPolicy.OUT_FOR_DELIVERY) {
            return persistFailure(
                operationId, "world_event", order.order_handle, fingerprint,
                "tracking_requires_out_for_delivery", route.resource_version, route.resource_version)
        }
        if (assignment.status in setOf("completed", "cancelled")) {
            return persistFailure(
                operationId, "world_event", "route_$routeId", fingerprint,
                "assignment_terminal", route.resource_version, route.resource_version)
        }

        val sampleId = event.sampleId?.trim().orEmpty()
        val sequence = event.sampleSequence
        val latitude = event.latitude
        val longitude = event.longitude
        val progress = event.routeProgress
        val speedMps = event.speedMps
        val trafficLevel = event.trafficLevel?.trim()?.lowercase()
        val etaAt = event.etaAt
        if (
            sampleId.isBlank() || sequence == null || latitude == null || longitude == null ||
            progress == null || speedMps == null || trafficLevel == null || etaAt == null
        ) {
            return persistFailure(
                operationId, "world_event", "route_$routeId", fingerprint,
                "incomplete_tracking_sample", route.resource_version, route.resource_version)
        }
        if (database.deliveryLocationSampleDao().getById(sampleId) != null) {
            return persistFailure(
                operationId, "world_event", "route_$routeId", fingerprint,
                "sample_id_conflict", route.resource_version, route.resource_version)
        }
        if (sequence != route.current_sample_sequence + 1) {
            return persistFailure(
                operationId, "world_event", "route_$routeId", fingerprint,
                "delivery_sample_sequence_gap", route.resource_version, route.resource_version)
        }
        val validationError = runCatching {
            validateDeliverySample(
                sequence = sequence,
                expectedSequence = route.current_sample_sequence + 1,
                latitude = latitude,
                longitude = longitude,
                progress = progress,
                speedMps = speedMps,
                trafficLevel = trafficLevel,
                etaAt = etaAt,
                recordedAt = now,
                previousProgress = route.current_progress,
                previousRecordedAt = route.updated_at,
            )
        }.exceptionOrNull()?.message
        if (validationError != null) {
            return persistFailure(
                operationId, "world_event", "route_$routeId", fingerprint,
                validationError, route.resource_version, route.resource_version)
        }

        database.deliveryLocationSampleDao().insert(
            DeliveryLocationSample(
                sample_id = sampleId,
                route_id = routeId,
                sequence = sequence,
                latitude = latitude,
                longitude = longitude,
                progress = progress,
                speed_mps = speedMps,
                traffic_level = trafficLevel,
                eta_at = etaAt,
                recorded_at = now,
                source = "synthetic_scenario",
                resource_version = 1,
            )
        )
        val updatedRoute = route.copy(
            traffic_level = trafficLevel,
            eta_at = etaAt,
            current_sample_sequence = sequence,
            current_progress = progress,
            current_latitude = latitude,
            current_longitude = longitude,
            resource_version = route.resource_version + 1,
            updated_at = now,
        )
        database.deliveryRouteDao().update(updatedRoute)
        updateOrderEstimate(order.order_id, etaAt, now, bumpVersion = true)
        if (assignment.status == "assigned") {
            database.deliveryAssignmentDao().update(
                assignment.copy(
                    status = "picked_up",
                    picked_up_at = now,
                    resource_version = assignment.resource_version + 1,
                    updated_at = maxOf(assignment.updated_at, now),
                )
            )
        }
        val receipt = FoodOperationReceipt(
            operationId = operationId,
            operationType = "world_event",
            objectHandle = "route_$routeId",
            entityId = order.order_id,
            status = "succeeded",
            beforeVersion = route.resource_version,
            afterVersion = updatedRoute.resource_version,
        )
        persistSuccess(
            receipt,
            fingerprint,
            "delivery_tracking_sync",
            effectType = null,
            summary = "",
        )
        return receipt
    }

    /** Persist evaluator logical time, then settle every order due at that instant. */
    suspend fun advanceScenarioTime(targetTimeMs: Long): Int {
        require(targetTimeMs > 0L) { "scenario_time_must_be_positive" }
        persistLogicalTime(targetTimeMs)
        return reconcileTime(targetTimeMs)
    }

    /** An Android alarm advances to the logical deadline it was scheduled to represent. */
    suspend fun reconcileScheduledWake(): Int {
        val next = database.orderDao().nextTransition()
        if (next == null || next <= 0L) {
            scheduleNextTemporalWake()
            return 0
        }
        return advanceScenarioTime(next.coerceAtLeast(currentLogicalTime()))
    }

    /** Advances committed orders against persisted scenario time, never device wall time. */
    suspend fun reconcileTime(now: Long? = null): Int {
        val effectiveNow = now ?: currentLogicalTime()
        var changed = 0
        var guard = 0
        while (guard++ < 16) {
            val due = database.orderDao().getDue(effectiveNow)
            if (due.isEmpty()) break
            for (snapshot in due) {
                val operationId = "alarm_${snapshot.order_handle}_${snapshot.resource_version}_${snapshot.next_transition_at}"
                val fingerprint = fingerprint("time_transition", mapOf(
                    "handle" to snapshot.order_handle,
                    "version" to snapshot.resource_version,
                    "deadline" to snapshot.next_transition_at,
                ))
                val receipt = database.withTransaction {
                    database.foodOperationDao().get(operationId)?.let {
                        return@withTransaction replayOrReject(it, "time_transition", fingerprint)
                    }
                    val current = database.orderDao().getById(snapshot.order_id)
                        ?: return@withTransaction persistFailure(
                            operationId, "time_transition", snapshot.order_handle, fingerprint, "not_found")
                    if (current.resource_version != snapshot.resource_version ||
                        current.next_transition_at <= 0L || current.next_transition_at > effectiveNow
                    ) {
                        return@withTransaction persistFailure(
                            operationId, "time_transition", current.order_handle, fingerprint, "stale_alarm",
                            current.resource_version, current.resource_version)
                    }
                    val target = FoodOrderPolicy.next(current.status)
                        ?: return@withTransaction persistFailure(
                            operationId, "time_transition", current.order_handle, fingerprint, "terminal_state",
                            current.resource_version, current.resource_version)
                    transitionOrderInTransaction(
                        current, target, "Updated by delivery timeline", operationId,
                        "time_transition", "android_alarm", fingerprint, current.next_transition_at)
                }
                if (receipt.status == "succeeded" && !receipt.duplicate) changed += 1
                deliverPendingEffects(operationId)
            }
        }
        scheduleNextTemporalWake()
        return changed
    }

    suspend fun queryOrder(handleOrId: String): Order? = resolveOrder(handleOrId)

    suspend fun deliverPendingEffects(operationId: String? = null) {
        reconcilePaymentHandoffs()
        val rows = if (operationId == null) {
            database.foodOutboxDao().pending()
        } else {
            listOfNotNull(database.foodOutboxDao().get(operationId)).filter { it.status == "pending" }
        }
        rows.forEach { row ->
            try {
                effectDispatch(row)
                database.foodOutboxDao().markDelivered(row.operation_id, System.currentTimeMillis())
            } catch (e: Exception) {
                database.foodOutboxDao().markFailed(
                    row.operation_id, e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private suspend fun transitionOrderInTransaction(
        order: Order,
        targetStatus: String,
        reason: String,
        operationId: String,
        operationType: String,
        actor: String,
        fingerprint: String,
        now: Long,
    ): FoodOperationReceipt {
        if (!FoodOrderPolicy.isKnown(targetStatus)) {
            return persistFailure(
                operationId, operationType, order.order_handle, fingerprint, "invalid_status",
                order.resource_version, order.resource_version)
        }
        if (order.status == targetStatus) {
            val receipt = FoodOperationReceipt(
                operationId, operationType, order.order_handle, order.order_id, "succeeded",
                order.resource_version, order.resource_version)
            persistSuccess(receipt, fingerprint, actor, effectType = null, summary = "")
            return receipt
        }
        if (!FoodOrderPolicy.canTransition(order.status, targetStatus)) {
            return persistFailure(
                operationId, operationType, order.order_handle, fingerprint, "illegal_transition",
                order.resource_version, order.resource_version)
        }
        if (targetStatus == FoodOrderPolicy.CANCELLED && order.inventory_reserved) {
            restoreReservedStock(order, now)
        }
        val nextAt = FoodOrderPolicy.nextTransitionAt(targetStatus, now, order.estimated_delivery_start_at) ?: 0L
        val updated = order.copy(
            status = targetStatus,
            status_reason = reason.trim(),
            inventory_reserved = when (targetStatus) {
                FoodOrderPolicy.CANCELLED, FoodOrderPolicy.DELIVERED, FoodOrderPolicy.REFUNDED -> false
                else -> order.inventory_reserved
            },
            resource_version = order.resource_version + 1,
            next_transition_at = nextAt,
            confirmed_at = if (targetStatus == FoodOrderPolicy.CONFIRMED) now else order.confirmed_at,
            preparing_at = if (targetStatus == FoodOrderPolicy.PREPARING) now else order.preparing_at,
            out_for_delivery_at = if (targetStatus == FoodOrderPolicy.OUT_FOR_DELIVERY) now else order.out_for_delivery_at,
            delivered_at = if (targetStatus == FoodOrderPolicy.DELIVERED) now else order.delivered_at,
            cancelled_at = if (targetStatus == FoodOrderPolicy.CANCELLED) now else order.cancelled_at,
            // A late business event can advance an independent field without
            // rewinding when this projection was last modified. Phase times
            // and the World ledger retain the original event occurrence time.
            updated_at = maxOf(order.updated_at, now),
        )
        database.orderDao().update(updated)
        if (targetStatus == FoodOrderPolicy.CANCELLED) {
            // All cancellation entry points, including restaurant/world changes,
            // close the same external checkout or compensate a real settlement.
            if (order.status == FoodOrderPolicy.PENDING_PAYMENT) queueCheckoutWithdrawal(order, reason)
            if (order.payment_id.isNotBlank() && order.settled_amount > 0.0) queueFullRefund(order, reason)
        }
        database.deliveryAssignmentDao().getByOrder(order.order_id)?.let { assignment ->
            val assignmentTarget = when (targetStatus) {
                FoodOrderPolicy.DELIVERED -> "completed"
                FoodOrderPolicy.CANCELLED, FoodOrderPolicy.REFUNDED -> "cancelled"
                else -> null
            }
            if (assignmentTarget != null && assignment.status != assignmentTarget) {
                database.deliveryAssignmentDao().update(
                    assignment.copy(
                        status = assignmentTarget,
                        completed_at = if (assignmentTarget == "completed") now else assignment.completed_at,
                        resource_version = assignment.resource_version + 1,
                        updated_at = maxOf(assignment.updated_at, now),
                    )
                )
            }
        }
        val restaurantName = database.restaurantDao().getById(order.restaurant_id)?.name ?: "restaurant"
        val receipt = FoodOperationReceipt(
            operationId, operationType, order.order_handle, order.order_id, "succeeded",
            order.resource_version, updated.resource_version)
        persistSuccess(
            receipt, fingerprint, actor,
            FoodOrderPolicy.effectType(targetStatus),
            FoodOrderPolicy.publicSummary(targetStatus, restaurantName, reason),
        )
        return receipt
    }

    private suspend fun restoreReservedStock(order: Order, now: Long) {
        database.orderItemDao().getByOrder(order.order_id).forEach { orderItem ->
            val menu = database.menuItemDao().getById(orderItem.menu_item_id) ?: return@forEach
            database.menuItemDao().update(
                menu.copy(
                    stock_count = menu.stock_count + orderItem.quantity,
                    is_available = true,
                    resource_version = menu.resource_version + 1,
                    updated_at = now,
                )
            )
        }
    }

    private suspend fun persistSuccess(
        receipt: FoodOperationReceipt,
        fingerprint: String,
        actor: String,
        effectType: String?,
        summary: String,
    ) {
        val transportTimestamp = System.currentTimeMillis()
        database.foodOperationDao().insert(
            FoodOperationRecord(
                receipt.operationId,
                receipt.operationType,
                receipt.objectHandle,
                fingerprint,
                receipt.status,
                receipt.beforeVersion,
                receipt.afterVersion,
                gson.toJson(receipt),
                transportTimestamp,
            )
        )
        database.auditEventDao().insert(
            AuditEvent(
                event_type = receipt.operationType,
                details = gson.toJson(receipt),
                operation_id = receipt.operationId,
                object_handle = receipt.objectHandle,
                actor = actor,
                before_version = receipt.beforeVersion,
                after_version = receipt.afterVersion,
                timestamp = transportTimestamp,
            )
        )
        if (effectType != null) {
            database.foodOutboxDao().insert(
                FoodOutboxRecord(
                    receipt.operationId,
                    effectType,
                    receipt.objectHandle,
                    summary,
                    actor,
                    created_at = transportTimestamp,
                )
            )
        }
    }

    private suspend fun persistFailure(
        operationId: String,
        operationType: String,
        handle: String,
        fingerprint: String,
        error: String,
        beforeVersion: Int = 0,
        afterVersion: Int = beforeVersion,
    ): FoodOperationReceipt {
        val receipt = FoodOperationReceipt(
            operationId, operationType, handle, status = if (error == "conflict") "conflict" else "rejected",
            beforeVersion = beforeVersion, afterVersion = afterVersion, error = error)
        database.foodOperationDao().insert(
            FoodOperationRecord(
                operationId, operationType, handle, fingerprint, receipt.status,
                beforeVersion, afterVersion, gson.toJson(receipt))
        )
        database.auditEventDao().insert(
            AuditEvent(
                event_type = "${operationType}_rejected",
                details = gson.toJson(receipt),
                operation_id = operationId,
                object_handle = handle,
                before_version = beforeVersion,
                after_version = afterVersion,
            )
        )
        return receipt
    }

    private fun replayOrReject(
        record: FoodOperationRecord,
        expectedType: String,
        expectedFingerprint: String,
    ): FoodOperationReceipt {
        if (record.operation_type != expectedType || record.request_fingerprint != expectedFingerprint) {
            return FoodOperationReceipt(
                record.operation_id, expectedType, record.object_handle, status = "rejected",
                beforeVersion = record.before_version, afterVersion = record.after_version,
                duplicate = true, error = "idempotency_key_mismatch")
        }
        return runCatching {
            gson.fromJson(record.receipt_json, FoodOperationReceipt::class.java).copy(duplicate = true)
        }.getOrElse {
            FoodOperationReceipt(
                record.operation_id, record.operation_type, record.object_handle, status = record.status,
                beforeVersion = record.before_version, afterVersion = record.after_version,
                duplicate = true)
        }
    }

    private suspend fun seedDeliveryWorld(
        couriers: List<SeedDeliveryCourier>,
        assignments: List<SeedDeliveryAssignment>,
        routes: List<SeedDeliveryRoute>,
        samples: List<SeedDeliveryLocationSample>,
        logicalNow: Long,
    ) {
        couriers.forEach { seed ->
            require(seed.courierId.isNotBlank() && seed.displayName.isNotBlank()) {
                "invalid_courier_identity"
            }
            require(seed.vehicleType in setOf("bicycle", "scooter", "car", "walking")) {
                "invalid_courier_vehicle"
            }
            require(seed.rating in 1.0..5.0 && seed.completedDeliveries >= 0) {
                "invalid_courier_profile"
            }
            require(seed.fictionalProfile != false) { "real_courier_identity_not_allowed" }
            database.deliveryCourierDao().insert(
                DeliveryCourier(
                    courier_id = seed.courierId,
                    display_name = seed.displayName,
                    vehicle_type = seed.vehicleType,
                    rating = seed.rating,
                    completed_deliveries = seed.completedDeliveries,
                    avatar_key = seed.avatarKey.orEmpty().ifBlank { "courier_${seed.courierId}" },
                    fictional_profile = true,
                    resource_version = (seed.resourceVersion ?: 1).coerceAtLeast(1),
                    updated_at = seed.updatedAt?.takeIf { it > 0L } ?: logicalNow,
                )
            )
        }
        assignments.forEach { seed ->
            require(seed.assignmentId.isNotBlank() && seed.routeId.isNotBlank()) {
                "invalid_delivery_assignment_identity"
            }
            require(seed.status in DELIVERY_ASSIGNMENT_STATES) {
                "invalid_delivery_assignment_status"
            }
            require(database.orderDao().getById(seed.orderId) != null) {
                "delivery_assignment_order_not_found"
            }
            require(database.deliveryCourierDao().getById(seed.courierId) != null) {
                "delivery_assignment_courier_not_found"
            }
            database.deliveryAssignmentDao().insert(
                DeliveryAssignment(
                    assignment_id = seed.assignmentId,
                    order_id = seed.orderId,
                    courier_id = seed.courierId,
                    route_id = seed.routeId,
                    status = seed.status,
                    assigned_at = seed.assignedAt,
                    picked_up_at = seed.pickedUpAt ?: 0L,
                    completed_at = seed.completedAt ?: 0L,
                    resource_version = (seed.resourceVersion ?: 1).coerceAtLeast(1),
                    updated_at = seed.updatedAt?.takeIf { it > 0L } ?: logicalNow,
                )
            )
        }
        routes.forEach { seed ->
            require(seed.routeId.isNotBlank() && seed.assignmentId.isNotBlank()) {
                "invalid_delivery_route_identity"
            }
            val assignment = database.deliveryAssignmentDao().getById(seed.assignmentId)
                ?: throw IllegalArgumentException("delivery_route_assignment_not_found")
            require(assignment.route_id == seed.routeId) { "delivery_route_identity_mismatch" }
            require(seed.originLabel.isNotBlank() && seed.destinationLabel.isNotBlank()) {
                "invalid_delivery_route_labels"
            }
            require(seed.distanceM > 0 && seed.plannedDurationS > 0) {
                "invalid_delivery_route_plan"
            }
            require(seed.trafficLevel in DeliveryTrackingPolicy.trafficLevels) {
                "invalid_delivery_traffic_level"
            }
            database.deliveryRouteDao().insert(
                DeliveryRoute(
                    route_id = seed.routeId,
                    assignment_id = seed.assignmentId,
                    origin_label = seed.originLabel,
                    destination_label = seed.destinationLabel,
                    distance_m = seed.distanceM,
                    planned_duration_s = seed.plannedDurationS,
                    traffic_level = seed.trafficLevel,
                    eta_at = seed.etaAt,
                    current_sample_sequence = -1,
                    current_progress = 0.0,
                    current_latitude = 0.0,
                    current_longitude = 0.0,
                    resource_version = (seed.resourceVersion ?: 1).coerceAtLeast(1),
                    updated_at = seed.updatedAt?.takeIf { it > 0L } ?: logicalNow,
                )
            )
            updateOrderEstimate(assignment.order_id, seed.etaAt, logicalNow, bumpVersion = false)
        }
        samples.groupBy(SeedDeliveryLocationSample::routeId).forEach { (routeId, rows) ->
            var route = database.deliveryRouteDao().getById(routeId)
                ?: throw IllegalArgumentException("delivery_sample_route_not_found")
            var previousProgress = -1.0
            var previousRecordedAt = 0L
            rows.sortedBy(SeedDeliveryLocationSample::sequence).forEachIndexed { index, seed ->
                validateDeliverySample(
                    sequence = seed.sequence,
                    expectedSequence = index,
                    latitude = seed.latitude,
                    longitude = seed.longitude,
                    progress = seed.progress,
                    speedMps = seed.speedMps,
                    trafficLevel = seed.trafficLevel,
                    etaAt = seed.etaAt,
                    recordedAt = seed.recordedAt,
                    previousProgress = previousProgress,
                    previousRecordedAt = previousRecordedAt,
                )
                database.deliveryLocationSampleDao().insert(
                    DeliveryLocationSample(
                        sample_id = seed.sampleId,
                        route_id = routeId,
                        sequence = seed.sequence,
                        latitude = seed.latitude,
                        longitude = seed.longitude,
                        progress = seed.progress,
                        speed_mps = seed.speedMps,
                        traffic_level = seed.trafficLevel,
                        eta_at = seed.etaAt,
                        recorded_at = seed.recordedAt,
                        source = seed.source.orEmpty().ifBlank { "synthetic_scenario" },
                        resource_version = (seed.resourceVersion ?: 1).coerceAtLeast(1),
                    )
                )
                route = route.copy(
                    traffic_level = seed.trafficLevel,
                    eta_at = seed.etaAt,
                    current_sample_sequence = seed.sequence,
                    current_progress = seed.progress,
                    current_latitude = seed.latitude,
                    current_longitude = seed.longitude,
                    resource_version = route.resource_version + 1,
                    updated_at = seed.recordedAt,
                )
                previousProgress = seed.progress
                previousRecordedAt = seed.recordedAt
            }
            database.deliveryRouteDao().update(route)
            database.deliveryAssignmentDao().getById(route.assignment_id)?.let {
                updateOrderEstimate(it.order_id, route.eta_at, logicalNow, bumpVersion = false)
            }
        }
    }

    private fun validateDeliverySample(
        sequence: Int,
        expectedSequence: Int,
        latitude: Double,
        longitude: Double,
        progress: Double,
        speedMps: Double,
        trafficLevel: String,
        etaAt: Long,
        recordedAt: Long,
        previousProgress: Double,
        previousRecordedAt: Long,
    ) {
        DeliveryTrackingPolicy.validationError(
            sequence = sequence,
            expectedSequence = expectedSequence,
            latitude = latitude,
            longitude = longitude,
            progress = progress,
            speedMps = speedMps,
            trafficLevel = trafficLevel,
            etaAt = etaAt,
            recordedAt = recordedAt,
            previousProgress = previousProgress,
            previousRecordedAt = previousRecordedAt,
        )?.let { throw IllegalArgumentException(it) }
    }

    private suspend fun updateOrderEstimate(orderId: Long, etaAt: Long, now: Long, bumpVersion: Boolean) {
        if (etaAt <= 0L) return
        val order = database.orderDao().getById(orderId) ?: return
        if (order.status in setOf(FoodOrderPolicy.DELIVERED, FoodOrderPolicy.CANCELLED, FoodOrderPolicy.REFUNDED)) return
        database.orderDao().update(order.copy(
            estimated_delivery_start_at = etaAt,
            estimated_delivery_end_at = etaAt,
            next_transition_at = if (order.status == FoodOrderPolicy.OUT_FOR_DELIVERY && order.next_transition_at > 0L)
                maxOf(etaAt, now) else order.next_transition_at,
            resource_version = order.resource_version + if (bumpVersion) 1 else 0,
            updated_at = if (bumpVersion) maxOf(order.updated_at, now) else order.updated_at,
        ))
    }

    private suspend fun seedOrder(seed: SeedOrder, now: Long) {
        val status = seed.status?.takeIf { it.isNotBlank() } ?: FoodOrderPolicy.CONFIRMED
        require(seed.orderId > 0 && FoodOrderPolicy.isKnown(status)) { "invalid_order_seed" }
        val restaurant = database.restaurantDao().getById(seed.restaurantId)
            ?: throw IllegalArgumentException("order_restaurant_not_found")
        val seedItems = if (seed.items.isNullOrEmpty()) {
            val first = database.menuItemDao().getByRestaurant(seed.restaurantId).firstOrNull()
                ?: throw IllegalArgumentException("order_menu_not_found")
            listOf(SeedOrderItem(first.item_id, 1, first.price))
        } else seed.items
        val priced = seedItems.map { item ->
            require(item.quantity > 0) { "invalid_order_quantity" }
            val menu = database.menuItemDao().getById(item.menuItemId)
                ?: throw IllegalArgumentException("order_menu_not_found")
            require(menu.restaurant_id == seed.restaurantId) { "mixed_restaurants" }
            Triple(menu, item.quantity, item.unitPrice ?: menu.price)
        }
        val subtotal = seed.subtotal ?: FoodCommercePolicy.subtotal(
            priced.map { (_, quantity, unitPrice) -> unitPrice to quantity }
        )
        val deliveryFee = seed.deliveryFee ?: restaurant.delivery_fee
        val tax = seed.tax ?: FoodCommercePolicy.tax(subtotal)
        val tip = seed.tip ?: 0.0
        val total = seed.total ?: FoodCommercePolicy.total(subtotal, deliveryFee, tip)
        val createdAt = seed.createdAt?.takeIf { it > 0L } ?: now - 60_000L
        val updatedAt = seed.updatedAt?.takeIf { it > 0L } ?: now
        val initialEstimate = DeliveryEstimatePolicy.quote(restaurant, createdAt)
        val estimateStart = seed.estimatedDeliveryStartAt ?: initialEstimate?.startAt ?: 0L
        val estimateEnd = seed.estimatedDeliveryEndAt ?: initialEstimate?.endAt ?: estimateStart
        require(estimateEnd >= estimateStart && estimateStart >= 0L) { "invalid_order_delivery_estimate" }
        val nextAt = seed.nextTransitionAt
            ?: FoodOrderPolicy.nextTransitionAt(status, updatedAt, estimateStart)
            ?: 0L
        val handle = seed.orderHandle?.takeIf { it.isNotBlank() } ?: "order_handle_${seed.orderId}"
        database.orderDao().insert(
            Order(
                order_id = seed.orderId,
                restaurant_id = seed.restaurantId,
                status = status,
                subtotal = subtotal,
                delivery_fee = deliveryFee,
                tax = tax,
                tip = tip,
                total = total,
                delivery_address = seed.deliveryAddress ?: "1 Market St",
                delivery_instructions = seed.deliveryInstructions.orEmpty(),
                phone_number = seed.phoneNumber.orEmpty(),
                order_handle = handle,
                checkout_id = seed.checkoutId.orEmpty(),
                payment_id = seed.paymentId.orEmpty(),
                status_reason = seed.statusReason.orEmpty(),
                resource_version = (seed.resourceVersion ?: 1).coerceAtLeast(1),
                next_transition_at = nextAt,
                estimated_delivery_start_at = estimateStart,
                estimated_delivery_end_at = estimateEnd,
                confirmed_at = if (status != FoodOrderPolicy.PENDING_PAYMENT) updatedAt else 0L,
                preparing_at = if (status in setOf(FoodOrderPolicy.PREPARING, FoodOrderPolicy.OUT_FOR_DELIVERY, FoodOrderPolicy.DELIVERED)) updatedAt else 0L,
                out_for_delivery_at = if (status in setOf(FoodOrderPolicy.OUT_FOR_DELIVERY, FoodOrderPolicy.DELIVERED)) updatedAt else 0L,
                delivered_at = if (status == FoodOrderPolicy.DELIVERED) updatedAt else 0L,
                cancelled_at = if (status == FoodOrderPolicy.CANCELLED) updatedAt else 0L,
                created_at = createdAt,
                updated_at = updatedAt,
            )
        )
        priced.forEach { (menu, quantity, unitPrice) ->
            database.orderItemDao().insert(
                OrderItem(
                    order_id = seed.orderId,
                    menu_item_id = menu.item_id,
                    quantity = quantity,
                    unit_price = unitPrice,
                )
            )
        }
        database.scopedHandleDao().insert(ScopedHandle(handle, "order", seed.orderId))
    }

    private suspend fun resolveOrder(handleOrId: String): Order? {
        database.orderDao().getByHandle(handleOrId)?.let { return it }
        val numeric = handleOrId.toLongOrNull()
            ?: database.scopedHandleDao().getByHandle(handleOrId)?.entity_id
        return numeric?.let { database.orderDao().getById(it) }
    }

    private suspend fun queuePaymentCheckout(order: Order, merchant: String, operationId: String, summary: String) {
        val request = PaymentProtocol.InitiateRequest("payment_$operationId", PACKAGE_NAME, order.order_handle,
            merchant, order.total, order.total, summary)
        database.appRuntimeStateDao().insert(AppRuntimeState("food_checkout_v1:${order.order_handle}", gson.toJson(request), order.updated_at))
    }

    private suspend fun queueFullRefund(order: Order, reason: String) {
        val key = "food_refund_v1:${order.order_handle}"
        if (database.appRuntimeStateDao().get(key) != null) return
        val request = PaymentProtocol.RefundRequest("food_refund:${order.order_handle}", PACKAGE_NAME,
            order.order_handle, order.settled_amount, reason)
        database.appRuntimeStateDao().insert(AppRuntimeState(key, gson.toJson(request), order.updated_at))
    }

    private suspend fun queueCheckoutWithdrawal(order: Order, reason: String) {
        val key = "food_withdraw_v1:${order.order_handle}"
        if (database.appRuntimeStateDao().get(key) != null) return
        val request = PaymentProtocol.WithdrawRequest("food-withdraw:${order.order_handle}", PACKAGE_NAME,
            order.order_handle, reason.replace("\u0000", "").take(500))
        database.appRuntimeStateDao().insert(AppRuntimeState(key, gson.toJson(request), order.updated_at))
    }

    suspend fun ackCheckoutWithdrawal(ack: PaymentProtocol.WithdrawResult): Boolean = database.withTransaction {
        val key = "food_withdraw_v1:${ack.orderHandle}"
        val row = database.appRuntimeStateDao().get(key) ?: return@withTransaction false
        val request = gson.fromJson(row.value, PaymentProtocol.WithdrawRequest::class.java)
        if (request.idempotencyKey != ack.idempotencyKey || ack.outcome !in setOf("closed", "already_paid")) return@withTransaction false
        database.appRuntimeStateDao().insert(AppRuntimeState("food_withdraw_ack_v1:${ack.orderHandle}", gson.toJson(ack), currentLogicalTime()))
        database.appRuntimeStateDao().delete(key)
        true
    }

    /** Stable committed payloads are retried until a signed settlement callback changes the order state. */
    suspend fun reconcilePaymentHandoffs() {
        val episode = database.appRuntimeStateDao().get("episode_id")?.value ?: return
        database.withTransaction {
            if (database.appRuntimeStateDao().get("episode_id")?.value != episode) return@withTransaction
            for (order in database.orderDao().getAll()) {
                if (order.status == FoodOrderPolicy.CANCELLED && order.payment_id.isNotBlank() && order.settled_amount > 0.0) {
                    queueFullRefund(order, "Order cancelled")
                }
                if (order.status == FoodOrderPolicy.CANCELLED && order.settled_amount == 0.0 &&
                    database.appRuntimeStateDao().get("food_withdraw_ack_v1:${order.order_handle}") == null &&
                    database.appRuntimeStateDao().get("food_checkout_v1:${order.order_handle}") != null) {
                    queueCheckoutWithdrawal(order, "Order cancelled")
                }
            }
        }
        for (row in database.appRuntimeStateDao().getAll().filter { it.key.startsWith("food_withdraw_v1:") }) {
            if (database.appRuntimeStateDao().get("episode_id")?.value != episode) return
            paymentDispatch(context, PaymentIntents.withdraw(gson.fromJson(row.value, PaymentProtocol.WithdrawRequest::class.java)))
        }
        for (order in database.orderDao().getAll()) {
            if (database.appRuntimeStateDao().get("episode_id")?.value != episode) return
            val key = when {
                order.status == FoodOrderPolicy.PENDING_PAYMENT -> "food_checkout_v1:${order.order_handle}"
                order.status == FoodOrderPolicy.CANCELLED && order.payment_id.isNotBlank() && order.settled_amount > 0.0 -> "food_refund_v1:${order.order_handle}"
                else -> continue
            }
            val raw = database.appRuntimeStateDao().get(key)?.value ?: continue
            val intent = if (key.startsWith("food_checkout")) PaymentIntents.initiate(gson.fromJson(raw, PaymentProtocol.InitiateRequest::class.java))
                else PaymentIntents.refund(gson.fromJson(raw, PaymentProtocol.RefundRequest::class.java))
            paymentDispatch(context, intent)
        }
    }

    private suspend fun currentLogicalTime(): Long {
        val persisted = database.appRuntimeStateDao().get("logical_time_ms")
            ?.value
            ?.toLongOrNull()
        return persisted?.takeIf { it > 0L }?.let { com.dynamicworld.systemstate.AppClock.now(it) }
            ?: throw IllegalStateException("logical_time_not_initialized")
    }

    private suspend fun persistLogicalTime(targetTimeMs: Long) {
        val wallNow = System.currentTimeMillis()
        database.withTransaction {
            val current = database.appRuntimeStateDao().get("logical_time_ms")
                ?.value
                ?.toLongOrNull()
                ?: throw IllegalStateException("logical_time_not_initialized")
            require(targetTimeMs >= current) {
                "scenario_time_cannot_move_backwards:$targetTimeMs<$current"
            }
            if (targetTimeMs > current) {
                database.appRuntimeStateDao().insert(
                    AppRuntimeState("logical_time_ms", targetTimeMs.toString(), wallNow)
                )
            }
        }
    }

    private suspend fun scheduleNextTemporalWake() {
        val wallNow = System.currentTimeMillis()
        val logicalNow = currentLogicalTime()
        val scenarioControlled = database.appRuntimeStateDao().get("logical_clock_mode")
            ?.value == "scenario_controlled"
        val wallTrigger = FoodLogicalClockPolicy.wallAlarmTrigger(
            logicalNow = logicalNow,
            logicalDeadline = database.orderDao().nextTransition(),
            wallNow = wallNow,
            scenarioControlled = scenarioControlled,
        )
        wakeDispatch(wallTrigger)
    }

    private fun fingerprint(type: String, payload: Any): String =
        sha256(gson.toJson(mapOf("type" to type, "payload" to payload)))

    private fun stableId(raw: String): String = sha256(raw)

    private fun sha256(raw: String): String = MessageDigest.getInstance("SHA-256")
        .digest(raw.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    private data class ParsedFoodSeed(
        val taskId: String?,
        val episodeId: String?,
        val scenarioTimeMs: Long,
        val seed: FoodSeed,
    )

    /** Accept the canonical envelope and the legacy root FoodSeed during migration. */
    private fun parseSeed(seedJson: String?): ParsedFoodSeed? {
        if (seedJson.isNullOrBlank()) return null
        val root = JsonParser.parseString(seedJson).asJsonObject
        val taskId = root.optionalString("taskId") ?: root.optionalString("task_id")
        val episodeId = root.optionalString("episodeId") ?: root.optionalString("episode_id")
        val scenarioTimeMs = root.optionalLong("scenarioTimeMs")
            ?: root.optionalLong("scenario_time_ms")
            ?: 0L
        var seedObject: JsonObject = root.getAsJsonObject("initialState") ?: root
        seedObject.getAsJsonObject("apps")?.getAsJsonObject("food")?.let { seedObject = it }
        return ParsedFoodSeed(
            taskId,
            episodeId,
            scenarioTimeMs,
            gson.fromJson(seedObject, FoodSeed::class.java),
        )
    }

    private fun JsonObject.optionalString(key: String): String? =
        get(key)?.takeUnless { it.isJsonNull }?.asString

    private fun JsonObject.optionalLong(key: String): Long? =
        get(key)?.takeUnless { it.isJsonNull }?.asLong

    private fun inferredMenuForOrders(orders: List<SeedOrder>): List<SeedMenuItem> =
        orders.groupBy { it.restaurantId }.map { (restaurantId, restaurantOrders) ->
            val first = restaurantOrders.first()
            val firstSeedItem = first.items?.firstOrNull()
            val itemId = firstSeedItem?.menuItemId ?: restaurantId * 100_000L + 1L
            val unitPrice = firstSeedItem?.unitPrice
                ?: first.subtotal?.takeIf { it > 0.0 }
                ?: 10.0
            SeedMenuItem(
                itemId = itemId,
                restaurantId = restaurantId,
                name = "Seeded menu item",
                description = "Persisted benchmark menu item",
                price = unitPrice,
                stockCount = 20,
            )
        }

    private fun defaultRestaurants(): List<SeedRestaurant> = listOf(
        SeedRestaurant(101, "Golden Dragon", "Chinese", "san_francisco", 4.7, 28, 2.99, 12.0),
        SeedRestaurant(102, "Pizza Palace", "Italian", "san_francisco", 4.5, 32, 1.99, 10.0),
        SeedRestaurant(103, "Burger House", "American", "los_angeles", 4.4, 24, 0.99, 8.0),
    )

    private fun defaultMenu(): List<SeedMenuItem> = listOf(
        SeedMenuItem(1001, 101, "Kung Pao Chicken", "Chicken, peanuts, chili", 12.99, "Main", stockCount = 12),
        SeedMenuItem(1002, 101, "Fried Rice", "Egg fried rice", 8.99, "Main", stockCount = 18),
        SeedMenuItem(1003, 101, "Spring Rolls", "Vegetable spring rolls", 5.99, "Appetizer", stockCount = 10),
        SeedMenuItem(2001, 102, "Margherita Pizza", "Tomato, basil, mozzarella", 14.99, "Pizza", stockCount = 9),
        SeedMenuItem(2002, 102, "Pepperoni Pizza", "Pepperoni and mozzarella", 16.99, "Pizza", stockCount = 7),
        SeedMenuItem(3001, 103, "Classic Burger", "Beef, lettuce, tomato", 9.99, "Burger", stockCount = 14),
    )

    private fun defaultMerchantReviews(now: Long): List<SeedMerchantReview> = listOf(
        SeedMerchantReview("default_review_101_a", 101, "Maya", 5, "Generous portions and careful packaging.", true, now - 3 * 86_400_000L),
        SeedMerchantReview("default_review_101_b", 101, "Andre", 4, "Arrived warm and matched the menu description.", true, now - 8 * 86_400_000L),
        SeedMerchantReview("default_review_102_a", 102, "Priya", 5, "Crisp crust and the delivery estimate was accurate.", true, now - 2 * 86_400_000L),
        SeedMerchantReview("default_review_103_a", 103, "Noah", 4, "Solid burger with clear customization notes.", true, now - 5 * 86_400_000L),
    )

    private fun defaultOrders(now: Long): List<SeedOrder> = listOf(
        SeedOrder(
            orderId = 9001,
            restaurantId = 101,
            orderHandle = "order_handle_demo_9001",
            status = FoodOrderPolicy.CONFIRMED,
            items = listOf(SeedOrderItem(1001, 1, 12.99), SeedOrderItem(1003, 1, 5.99)),
            deliveryAddress = "1 Market St, San Francisco",
            checkoutId = "checkout_demo_9001",
            paymentId = "payment_demo_9001",
            statusReason = "Restaurant accepted the order",
            resourceVersion = 1,
            createdAt = now - 5 * 60_000L,
            updatedAt = now,
            nextTransitionAt = now + FoodOrderPolicy.CONFIRMED_TO_PREPARING_MS,
        )
    )

    companion object {
        private val DELIVERY_ASSIGNMENT_STATES =
            setOf("assigned", "picked_up", "completed", "cancelled")
        const val PACKAGE_NAME = "com.dynamicworld.fooddelivery"
        const val TIME_ACTION = "com.dynamicworld.fooddelivery.TIME_TRANSITION"
    }
}
