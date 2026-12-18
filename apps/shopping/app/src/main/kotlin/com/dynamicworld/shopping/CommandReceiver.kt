package com.dynamicworld.shopping

import android.app.Activity
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Base64
import android.util.Log
import androidx.room.withTransaction
import com.google.gson.Gson
import com.dynamicworld.shopping.database.*
import com.dynamicworld.paymentprotocol.PaymentIntents
import com.dynamicworld.paymentprotocol.PaymentProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

class CommandReceiver : BroadcastReceiver() {
    private val gson = Gson()

    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        scope.launch {
            try {
                val db = ShoppingDatabase.get(context)
                when (intent.action) {
                    "com.dynamicworld.shopping.RESET" -> { com.dynamicworld.shopping.domain.shoppingPriceAlerts(context).reset(); handleReset(context, db, decode(intent, "task_seed_b64")) }
                    "com.dynamicworld.shopping.INJECT_EVENT" -> { handleEvent(context, db, decode(intent, "payload_b64")); com.dynamicworld.shopping.domain.shoppingPriceAlerts(context).evaluate() }
                    "com.dynamicworld.shopping.APP_FUNCTION" -> handleFunction(
                        context,
                        db,
                        intent.getStringExtra("function_name") ?: return@launch,
                        decodeArgs(intent),
                    )
                    "com.dynamicworld.shopping.QUERY_STATE" -> Log.d(
                        "ShoppingMarket",
                        "products=${db.productDao().getAll().size} orders=${db.orderDao().getAll().size}",
                    )
                }
                recoverPendingWorldEffects(context, db)
                recoverPaymentHandoffs(context, db)
                pending.setResultCode(Activity.RESULT_OK)
                pending.setResultData("shopping_applied")
            } catch (e: Exception) {
                Log.e("ShoppingMarket", "command failed", e)
                pending.setResultCode(Activity.RESULT_CANCELED)
                pending.setResultData("shopping_rejected:${e::class.java.simpleName}")
            } finally {
                pending.finish()
            }
        }
    }

    private fun decode(intent: Intent, key: String): String {
        val value = intent.getStringExtra(key) ?: throw IllegalArgumentException("missing_$key")
        return String(Base64.decode(value, Base64.DEFAULT), Charsets.UTF_8)
    }

    private fun decodeArgs(intent: Intent): String = intent.getStringExtra("args_b64")?.let {
        String(Base64.decode(it, Base64.DEFAULT), Charsets.UTF_8)
    } ?: intent.getStringExtra("args") ?: "{}"

    private suspend fun handleReset(context: Context, db: ShoppingDatabase, raw: String) {
        val seed = JSONObject(raw)
        val initial = seed.optJSONObject("initial_state") ?: seed.optJSONObject("initialState")
            ?: throw IllegalArgumentException("missing_initial_state")
        val scenarioTime = seed.optLong("scenario_time_ms", seed.optLong("scenarioTimeMs", 0L))
            .takeIf { it > 0L } ?: System.currentTimeMillis()
        (context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)?.cancelAll()
        db.clearAllTables()
        db.runtimeDao().insert(AppRuntimeState("reset_in_progress", "1", scenarioTime))
        forEachObject(initial.opt("products")) { key, row ->
            val sku = row.optString("sku", key)
            db.productDao().insert(
                Product(
                    sku = sku,
                    product_id = row.optString("product_id", sku),
                    title = row.optString("title", "Product"),
                    brand = row.optString("brand", ""),
                    category = row.optString("category", "General"),
                    seller = row.optString("seller", "Shopping Market"),
                    description = row.optString("description", ""),
                    price_minor = row.optLong("price_minor", 0L),
                    currency = row.optString("currency", "USD"),
                    stock_count = row.optInt("stock_count", 0),
                    available = row.optBoolean("available", true),
                    rating = row.optDouble("rating", 0.0),
                    delivery_days = row.optInt("delivery_days", 3),
                    variant_label = row.optString("variant_label", row.optString("variant", "")),
                    option_values = row.optString("option_values", row.optJSONObject("options")?.toString() ?: "{}"),
                    resource_version = row.optInt("resource_version", 1),
                    updated_at = row.optLong("updated_at", scenarioTime),
                )
            )
        }
        forEachObject(initial.opt("reviews")) { key, row ->
            db.productReviewDao().insert(
                ProductReview(
                    review_id = row.optString("review_id", key),
                    sku = row.optString("sku", ""),
                    rating = row.optInt("rating", 0).coerceIn(1, 5),
                    title = row.optString("title", "Verified purchase"),
                    body = row.optString("body", ""),
                    author_label = row.optString("author_label", "Customer"),
                    verified_purchase = row.optBoolean("verified_purchase", false),
                    media_type = row.optString("media_type", "none"),
                    created_at = row.optLong("created_at", scenarioTime),
                    helpful_count = row.optInt("helpful_count", 0).coerceAtLeast(0),
                )
            )
        }
        forEachObject(initial.opt("support")) { key, row ->
            db.supportRequestDao().insert(
                SupportRequest(
                    support_id = row.optString("support_id", key),
                    order_id = row.optString("order_id", ""),
                    topic = row.optString("topic", "Order help"),
                    message = row.optString("message", "Please help with this order."),
                    status = row.optString("status", "open"),
                    created_at = row.optLong("created_at", scenarioTime),
                    updated_at = row.optLong("updated_at", scenarioTime),
                )
            )
        }
        val seededAddresses = mutableListOf<ShoppingAddress>()
        forEachObject(initial.opt("addresses")) { key, row ->
            seededAddresses += ShoppingAddress(
                address_id = row.optString("address_id", key),
                label = row.optString("label", "Address"),
                recipient = row.optString("recipient", "Jordan Lee"),
                line1 = row.optString("line1", row.optString("address", "100 Century Avenue, Pudong")),
                city_region = row.optString("city_region", "Shanghai"),
                postal_code = row.optString("postal_code", "200120"),
                delivery_instructions = row.optString("delivery_instructions", ""),
                is_selected = row.optBoolean("is_selected", false),
                is_validated = row.optBoolean("is_validated", true),
                updated_at = row.optLong("updated_at", scenarioTime),
            )
        }
        val addresses = seededAddresses.ifEmpty {
            listOf(
                ShoppingAddress("home", "Home", "Jordan Lee", "100 Century Avenue, Pudong", "Shanghai", "200120", "Leave with the front desk", true, true, scenarioTime),
                ShoppingAddress("office", "Office", "Jordan Lee", "500 Zhangyang Road, Pudong", "Shanghai", "200120", "Reception on floor 8", false, true, scenarioTime),
            )
        }.let { rows ->
            if (rows.any { it.is_selected }) rows else rows.mapIndexed { index, row -> row.copy(is_selected = index == 0) }
        }
        addresses.forEach { db.shoppingAddressDao().insert(it) }

        val seededDeliveryOptions = mutableListOf<DeliveryOption>()
        forEachObject(initial.opt("delivery_options")) { key, row ->
            seededDeliveryOptions += DeliveryOption(
                option_id = row.optString("option_id", key),
                label = row.optString("label", "Delivery"),
                description = row.optString("description", ""),
                fee_minor = row.optLong("fee_minor", 0L),
                eta_days = row.optInt("eta_days", 4).coerceAtLeast(1),
                is_selected = row.optBoolean("is_selected", false),
                available = row.optBoolean("available", true),
                updated_at = row.optLong("updated_at", scenarioTime),
            )
        }
        val deliveryOptions = seededDeliveryOptions.ifEmpty {
            listOf(
                DeliveryOption("standard", "Standard delivery", "Best value · consolidated delivery", 0, 4, true, true, scenarioTime),
                DeliveryOption("express", "Express delivery", "Arrives sooner with priority handling", 899, 2, false, true, scenarioTime),
            )
        }.let { rows ->
            if (rows.any { it.is_selected && it.available }) rows
            else rows.mapIndexed { index, row -> row.copy(is_selected = index == 0 && row.available) }
        }
        deliveryOptions.forEach { db.deliveryOptionDao().insert(it) }
        db.searchPreferenceDao().insert(SearchPreference(updated_at = scenarioTime))
        forEachObject(initial.opt("cart")) { key, row ->
            val sku = row.optString("sku", key)
            db.cartDao().insert(
                CartItem(
                    sku = sku,
                    quantity = row.optInt("quantity", 1),
                    unit_price_minor = row.optLong("unit_price_minor", db.productDao().get(sku)?.price_minor ?: 0L),
                    observed_resource_version = row.optInt("observed_resource_version", db.productDao().get(sku)?.resource_version ?: 1),
                    added_at = row.optLong("added_at", scenarioTime),
                )
            )
        }
        forEachObject(initial.opt("orders")) { key, row ->
            val orderId = row.optString("order_id", key)
            db.orderDao().insert(
                ShoppingOrder(
                    order_id = orderId,
                    status = row.optString("status", "paid"),
                    total_minor = row.optLong("total_minor", 0L),
                    currency = row.optString("currency", "USD"),
                    item_summary = row.optString("item_summary", ""),
                    delivery_address_snapshot = row.optString("delivery_address_snapshot", ""),
                    delivery_option_snapshot = row.optString("delivery_option_snapshot", "Standard delivery"),
                    delivery_fee_minor = row.optLong("delivery_fee_minor", 0L),
                    delivery_eta_ms = row.optLong("delivery_eta_ms", 0L),
                    tracking_status = row.optString("tracking_status", "preparing"),
                    checkout_id = row.optString("checkout_id", ""),
                    payment_id = row.optString("payment_id", ""),
                    payment_receipt_id = row.optString("payment_receipt_id", ""),
                    payment_result_version = row.optLong("payment_result_version", 0L),
                    payment_result_idempotency_key = row.optString("payment_result_idempotency_key", ""),
                    settled_amount_minor = row.optLong("settled_amount_minor", 0L),
                    resource_version = row.optInt("resource_version", 1),
                    created_at = row.optLong("created_at", scenarioTime),
                    updated_at = row.optLong("updated_at", scenarioTime),
                )
            )
            val lines = row.optJSONArray("lines")
            if (lines != null) {
                for (index in 0 until lines.length()) {
                    val line = lines.optJSONObject(index) ?: continue
                    db.orderLineDao().insert(
                        OrderLine(
                            order_id = orderId,
                            sku = line.optString("sku"),
                            title_snapshot = line.optString("title_snapshot", line.optString("title", "Item")),
                            variant_snapshot = line.optString("variant_snapshot", line.optString("variant_label", "")),
                            quantity = line.optInt("quantity", 1),
                            unit_price_minor = line.optLong("unit_price_minor", 0L),
                            fulfillment_status = line.optString("fulfillment_status", "paid"),
                        )
                    )
                }
            }
        }
        db.runtimeDao().insert(
            AppRuntimeState(
                "task_id",
                seed.optString("task_id", seed.optString("taskId", "manual_reset")),
                scenarioTime,
            )
        )
        db.runtimeDao().insert(
            AppRuntimeState("reset_generation", System.currentTimeMillis().toString(), scenarioTime)
        )
        db.runtimeDao().insert(AppRuntimeState("scenario_time_ms", scenarioTime.toString(), scenarioTime))
        db.runtimeDao().delete("reset_in_progress")
        db.runtimeDao().insert(
            AppRuntimeState(
                "episode_id",
                seed.optString("episode_id", seed.optString("episodeId", "manual_reset")),
                scenarioTime,
            )
        )
    }

    internal suspend fun handleEvent(
        context: Context,
        db: ShoppingDatabase,
        raw: String,
    ) {
        val event = JSONObject(raw)
        val eventId = event.optString("event_id")
        val type = event.optString("event_type")
        val handle = event.optString("object_handle")
        val occurredAt = event.optLong("occurred_at", System.currentTimeMillis())
        require(eventId.isNotBlank() && type.isNotBlank() && handle.isNotBlank()) {
            "world event requires event_id, event_type, and object_handle"
        }
        val ledgerKey = "world_event:$eventId"
        db.withTransaction {
        db.runtimeDao().get(ledgerKey)?.let { previous ->
            require(com.google.gson.JsonParser.parseString(previous.value) == com.google.gson.JsonParser.parseString(raw)) { "event_id_payload_mismatch" }
            return@withTransaction
        }
        require(occurredAt > 0L) { "invalid_occurred_at" }
        var notifyUser = true
        val summary = when (type) {
            "product_changed" -> {
                val product = db.productDao().get(handle)
                    ?: throw IllegalArgumentException("unknown_product")
                require(occurredAt >= product.updated_at) { "stale_world_event" }
                val stock = com.dynamicworld.shopping.domain.checkedShoppingInteger(event.optLong("stock_count", product.stock_count.toLong()), 0, Int.MAX_VALUE)
                val price = event.optLong("price_minor", product.price_minor)
                require(price >= 0L) { "invalid_price" }
                val updated = product.copy(
                    price_minor = price,
                    stock_count = stock,
                    available = event.optBoolean("available", stock > 0),
                    delivery_days = event.optInt("delivery_days", product.delivery_days),
                    resource_version = product.resource_version + 1,
                    updated_at = occurredAt,
                )
                db.productDao().update(updated)
                // Cart notices are independent of explicit PriceAlerts subscriptions.
                // The receiver evaluates those after the catalogue update commits.
                notifyUser = db.cartDao().get(handle) != null && (
                    updated.price_minor != product.price_minor ||
                    (updated.available && updated.stock_count > 0) != (product.available && product.stock_count > 0)
                )
                when {
                    !updated.available || updated.stock_count == 0 -> "${updated.title} is out of stock"
                    !product.available && updated.available && updated.stock_count > 0 ->
                        "${updated.title} is back in stock"
                    updated.price_minor < product.price_minor ->
                        "${updated.title} price dropped to ${com.dynamicworld.shopping.domain.shoppingMoney(updated.price_minor, updated.currency)}"
                    updated.price_minor > product.price_minor ->
                        "${updated.title} price changed to ${com.dynamicworld.shopping.domain.shoppingMoney(updated.price_minor, updated.currency)}"
                    else -> "${updated.title} listing changed"
                }
            }
            "order_status_changed" -> {
                val order = db.orderDao().get(handle)
                    ?: throw IllegalArgumentException("unknown_order")
                require(occurredAt >= order.updated_at) { "stale_world_event" }
                val targetStatus = event.optString("status", order.status)
                val targetTracking = event.optString("tracking_status", order.tracking_status)
                val stageKey = "world_fulfillment_stage:$handle"
                val stage = db.runtimeDao().get(stageKey)?.value?.toIntOrNull()
                    ?: com.dynamicworld.shopping.domain.shoppingFulfillmentStage(order.status, order.tracking_status)
                require(com.dynamicworld.shopping.domain.allowedShoppingWorldTransition(order.status, order.tracking_status, targetStatus, targetTracking, stage)) { "invalid_order_transition" }
                val updated = order.copy(
                    status = targetStatus,
                    tracking_status = targetTracking,
                    delivery_eta_ms = event.optLong("delivery_eta_ms", order.delivery_eta_ms),
                    resource_version = order.resource_version + 1,
                    updated_at = occurredAt,
                )
                db.orderDao().update(updated)
                db.runtimeDao().insert(AppRuntimeState(stageKey, maxOf(stage,
                    com.dynamicworld.shopping.domain.shoppingFulfillmentStage(targetStatus, targetTracking)).toString(), occurredAt))
                when {
                    updated.tracking_status != order.tracking_status ->
                        "Order ${updated.order_id}: ${updated.tracking_status}"
                    updated.delivery_eta_ms != order.delivery_eta_ms ->
                        "Order ${updated.order_id} delivery estimate updated"
                    else -> "Order ${updated.order_id}: ${updated.status}"
                }
            }
            else -> throw IllegalArgumentException("unsupported_shopping_world_event")
        }
        db.auditDao().insert(AuditEvent(0, "world_$type", handle, "world", raw, occurredAt))
        val scenarioTime = maxOf(occurredAt, db.runtimeDao().get("scenario_time_ms")?.value?.toLongOrNull() ?: 0L)
        db.runtimeDao().insert(AppRuntimeState("scenario_time_ms", scenarioTime.toString(), scenarioTime))
        db.runtimeDao().insert(AppRuntimeState(ledgerKey, raw, occurredAt))
        if (notifyUser) db.runtimeDao().insert(AppRuntimeState("world_effect:$eventId", JSONObject()
            .put("type", type).put("handle", handle).put("summary", summary)
            .put("occurred_at", occurredAt)
            .put("title", event.optString("notification_title", summary).ifBlank { summary }.take(160))
            .put("text", event.optString("notification_text", event.optString("notification_title", summary)).ifBlank { summary }.take(512))
            .toString(), occurredAt))
        }
    }

    private suspend fun handleFunction(
        context: Context,
        db: ShoppingDatabase,
        functionName: String,
        argsRaw: String,
    ) {
        val args = JSONObject(argsRaw)
        when (functionName) {
            "ADD_TO_CART" -> addToCart(context, db, args.optString("sku"), args.optInt("quantity", 1), "typed")
            "SET_CART_QUANTITY" -> setCartQuantity(context, db, args.optString("sku"), args.optInt("quantity", 0), "typed")
            "REMOVE_FROM_CART" -> removeFromCart(context, db, args.optString("sku"), "typed")
            "ACCEPT_CART_CHANGES" -> acceptCartChanges(context, db, "typed")
            "CHECKOUT" -> checkout(context, db, args.optString("order_id", ""), "typed")
            "BEGIN_PAYMENT_CHECKOUT" -> beginPaymentCheckout(context, db, "typed")
            "CANCEL_ORDER" -> cancelOrder(context, db, args.optString("order_id"), "typed")
            "REQUEST_REFUND" -> requestRefund(context, db, args.optString("order_id"), args.optString("reason"), "typed")
            "OPEN_SUPPORT" -> openSupportRequest(context, db, args.optString("order_id"), args.optString("topic", "Order help"), args.optString("message"), "typed")
            "SELECT_ADDRESS" -> selectAddress(db, args.optString("address_id"), "typed")
            "SELECT_DELIVERY_OPTION" -> selectDeliveryOption(db, args.optString("option_id"), "typed")
        }
    }

    companion object {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val worldEffectMutex = kotlinx.coroutines.sync.Mutex()

        /** The event ledger, business state and pending publication commit together. */
        suspend fun recoverPendingWorldEffects(context: Context, db: ShoppingDatabase) {
            worldEffectMutex.lock()
            try {
                for (row in db.runtimeDao().getAll().filter { it.key.startsWith("world_effect:") }) {
                    val effect = JSONObject(row.value)
                    EffectEmitter.emit(context, effect.getString("type"), effect.getString("handle"),
                        effect.getString("summary"), "world_event", effect.getLong("occurred_at"),
                        effect.getString("title"), effect.getString("text"), eventId = row.key.removePrefix("world_effect:"))
                    // This marks publication attempted, not user receipt. A crash before deletion
                    // replays the same event identity, which downstream ingress deduplicates.
                    db.runtimeDao().delete(row.key)
                }
            } finally { worldEffectMutex.unlock() }
        }


        suspend fun addToCart(
            context: Context,
            db: ShoppingDatabase,
            sku: String,
            quantity: Int,
            actor: String,
        ): com.dynamicworld.shopping.domain.CartMutationResult = db.withTransaction {
            val product = db.productDao().get(sku)
                ?: return@withTransaction com.dynamicworld.shopping.domain.CartMutationResult.rejected("unknown_product")
            val existing = db.cartDao().get(sku)
            val decision = com.dynamicworld.shopping.domain.cartQuantityDecision(
                existing?.quantity, quantity, product.stock_count, product.available, add = true,
            )
            if (!decision.accepted) return@withTransaction decision
            val now = logicalNow(db)
            db.cartDao().insert(CartItem(sku, decision.quantity, product.price_minor,
                product.resource_version, existing?.added_at ?: now))
            db.auditDao().insert(AuditEvent(0, "cart_item_added", sku, actor, "{\"quantity\":$quantity}", now))
            decision
        }

        suspend fun checkout(
            context: Context,
            db: ShoppingDatabase,
            requestedOrderId: String,
            actor: String,
        ) {
            db.withTransaction {
                val cart = db.cartDao().getAll()
                if (cart.isEmpty()) return@withTransaction
                val products = cart.mapNotNull { item -> db.productDao().get(item.sku)?.let { item to it } }
                val conflicts = cart.mapNotNull { item ->
                    val product = db.productDao().get(item.sku)
                    when {
                        product == null -> "${item.sku}: unavailable listing"
                        !product.available || item.quantity > product.stock_count -> "${product.title}: stock changed"
                        item.unit_price_minor != product.price_minor || item.observed_resource_version != product.resource_version ->
                            "${product.title}: price or listing changed"
                        else -> null
                    }
                }
                if (products.size != cart.size || conflicts.isNotEmpty()) {
                    val now = logicalNow(db)
                    db.runtimeDao().insert(
                        AppRuntimeState(
                            "checkout_conflict",
                            JSONObject().put("lines", JSONArray(conflicts)).put("updated_at", now).toString(),
                            now,
                        )
                    )
                    EffectEmitter.emit(context, "checkout_conflict", "cart", conflicts.joinToString("; "), actor)
                    return@withTransaction
                }
                com.dynamicworld.shopping.domain.shoppingCurrencyConflict(products.map { it.second.currency })?.let { reason ->
                    val now = logicalNow(db)
                    db.runtimeDao().insert(AppRuntimeState("checkout_conflict", JSONObject().put("lines", JSONArray(listOf(reason))).toString(), now))
                    return@withTransaction
                }
                val address = db.shoppingAddressDao().getSelected()
                val deliveryOption = db.deliveryOptionDao().getSelected()
                if (address == null || !address.is_validated || deliveryOption == null) return@withTransaction
                val total = products.sumOf { (item, product) -> product.price_minor * item.quantity } + deliveryOption.fee_minor
                val orderId = nextOrderId(db, requestedOrderId, products.map { it.second.sku })
                val now = logicalNow(db)
                products.forEach { (item, product) ->
                    db.productDao().update(
                        product.copy(
                            stock_count = product.stock_count - item.quantity,
                            available = product.stock_count - item.quantity > 0,
                            resource_version = product.resource_version + 1,
                            updated_at = now,
                        )
                    )
                }
                db.orderDao().insert(
                    ShoppingOrder(
                        order_id = orderId,
                        status = "paid",
                        total_minor = total,
                        item_summary = products.joinToString(", ") { (item, product) -> "${product.title}${product.variant_label.takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""} ×${item.quantity}" },
                        delivery_address_snapshot = formatAddress(address),
                        delivery_option_snapshot = deliveryOption.label,
                        delivery_fee_minor = deliveryOption.fee_minor,
                        delivery_eta_ms = now + minOf(products.maxOf { it.second.delivery_days }, deliveryOption.eta_days) * 86_400_000L,
                        created_at = now,
                        updated_at = now,
                    )
                )
                products.forEach { (item, product) ->
                    db.orderLineDao().insert(
                        OrderLine(
                            order_id = orderId,
                            sku = product.sku,
                            title_snapshot = product.title,
                            variant_snapshot = product.variant_label,
                            quantity = item.quantity,
                            unit_price_minor = product.price_minor,
                        )
                    )
                }
                db.cartDao().deleteAll()
                db.runtimeDao().delete("checkout_conflict")
                db.auditDao().insert(AuditEvent(0, "order_placed", orderId, actor, "{\"total_minor\":$total}", now))
                EffectEmitter.emit(context, "order_placed", orderId, "Order placed: $orderId", actor)
            }
            com.dynamicworld.pricealerts.PriceAlerts(context, com.dynamicworld.shopping.domain.ShoppingAlertSource(context, db)).evaluate()
        }

        /**
         * The user-facing checkout path.  It creates a reserved, pending order,
         * then asks the signed Payment app to present its own confirmation UI.
         * The order is only marked paid by Payment's protected callback.
         */
        suspend fun beginPaymentCheckout(
            context: Context,
            db: ShoppingDatabase,
            actor: String,
            paymentDispatch: (Context, Intent) -> Boolean = PaymentIntents::send,
        ): String? {
            val orderId = db.withTransaction {
                val existingId = db.runtimeDao().get(PENDING_PAYMENT_ORDER_KEY)?.value
                if (!existingId.isNullOrBlank() && db.orderDao().get(existingId)?.status == "pending_payment") {
                    return@withTransaction existingId
                }
                val cart = db.cartDao().getAll()
                if (cart.isEmpty()) return@withTransaction null
                val products = cart.mapNotNull { item -> db.productDao().get(item.sku)?.let { item to it } }
                val conflicts = cart.mapNotNull { item ->
                    val product = db.productDao().get(item.sku)
                    when {
                        product == null -> "${item.sku}: unavailable listing"
                        !product.available || item.quantity > product.stock_count -> "${product.title}: stock changed"
                        item.unit_price_minor != product.price_minor || item.observed_resource_version != product.resource_version ->
                            "${product.title}: price or listing changed"
                        else -> null
                    }
                }
                if (products.size != cart.size || conflicts.isNotEmpty()) {
                    val now = logicalNow(db)
                    db.runtimeDao().insert(
                        AppRuntimeState(
                            "checkout_conflict",
                            JSONObject().put("lines", JSONArray(conflicts)).put("updated_at", now).toString(),
                            now,
                        )
                    )
                    EffectEmitter.emit(context, "checkout_conflict", "cart", conflicts.joinToString("; "), actor)
                    return@withTransaction null
                }
                com.dynamicworld.shopping.domain.shoppingCurrencyConflict(products.map { it.second.currency })?.let { reason ->
                    val now = logicalNow(db)
                    db.runtimeDao().insert(AppRuntimeState("checkout_conflict", JSONObject().put("lines", JSONArray(listOf(reason))).toString(), now))
                    return@withTransaction null
                }
                val address = db.shoppingAddressDao().getSelected()
                val deliveryOption = db.deliveryOptionDao().getSelected()
                if (address == null || !address.is_validated || deliveryOption == null) {
                    val now = logicalNow(db)
                    db.runtimeDao().insert(AppRuntimeState("checkout_conflict", "{\"lines\":[\"Select a valid address and delivery option\"]}", now))
                    return@withTransaction null
                }
                val total = products.sumOf { (item, product) -> product.price_minor * item.quantity } + deliveryOption.fee_minor
                val id = nextOrderId(db, "", products.map { it.second.sku })
                val now = logicalNow(db)
                val order = ShoppingOrder(
                    order_id = id,
                    status = "pending_payment",
                    total_minor = total,
                    item_summary = products.joinToString(", ") { (item, product) ->
                        "${product.title}${product.variant_label.takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""} ×${item.quantity}"
                    },
                    delivery_address_snapshot = formatAddress(address),
                    delivery_option_snapshot = deliveryOption.label,
                    delivery_fee_minor = deliveryOption.fee_minor,
                    delivery_eta_ms = now + minOf(products.maxOf { it.second.delivery_days }, deliveryOption.eta_days) * 86_400_000L,
                    tracking_status = "payment_pending",
                    created_at = now,
                    updated_at = now,
                )
                val summary = runCatching {
                    com.dynamicworld.shopping.domain.shoppingCheckoutSummary(order, products.map { (item, product) ->
                        com.dynamicworld.shopping.domain.ShoppingCheckoutLine(
                            product.title, product.brand, product.variant_label, item.quantity, product.price_minor,
                        )
                    })
                }.getOrElse {
                    db.runtimeDao().insert(AppRuntimeState("checkout_conflict", "{\"lines\":[\"Order details exceed the payment confirmation limit\"]}", now))
                    return@withTransaction null
                }
                products.forEach { (item, product) ->
                    db.productDao().update(
                        product.copy(
                            stock_count = product.stock_count - item.quantity,
                            available = product.stock_count - item.quantity > 0,
                            resource_version = product.resource_version + 1,
                            updated_at = now,
                        )
                    )
                }
                db.orderDao().insert(order)
                db.runtimeDao().insert(AppRuntimeState(
                    com.dynamicworld.paymentprotocol.CheckoutSummary.key(id), summary, now,
                ))
                products.forEach { (item, product) ->
                    db.orderLineDao().insert(
                        OrderLine(
                            order_id = id,
                            sku = product.sku,
                            title_snapshot = product.title,
                            variant_snapshot = product.variant_label,
                            quantity = item.quantity,
                            unit_price_minor = product.price_minor,
                            fulfillment_status = "payment_pending",
                        )
                    )
                }
                // The pending order now owns the reserved inventory. Clearing
                // the cart avoids treating our own stock/version reservation
                // as an external cart conflict if the user postpones payment.
                db.cartDao().deleteAll()
                db.runtimeDao().insert(AppRuntimeState(PENDING_PAYMENT_ORDER_KEY, id, now))
                db.runtimeDao().insert(AppRuntimeState(PENDING_PAYMENT_KEY, paymentIdempotencyKey(id), now))
                db.runtimeDao().delete("checkout_conflict")
                db.auditDao().insert(AuditEvent(0, "payment_checkout_started", id, actor, "{\"total_minor\":$total}", now))
                id
            } ?: return null

            com.dynamicworld.pricealerts.PriceAlerts(context, com.dynamicworld.shopping.domain.ShoppingAlertSource(context, db)).evaluate()
            val order = db.orderDao().get(orderId) ?: return null
            val sent = sendPaymentInitiation(context, db, order, paymentDispatch)
            if (!sent) {
                db.auditDao().insert(
                    AuditEvent(0, "payment_checkout_dispatch_failed", orderId, actor, "{}", logicalNow(db))
                )
                EffectEmitter.emit(context, "payment_checkout_dispatch_failed", orderId, "Payment app could not be opened", actor)
            }
            return orderId
        }

        /** Applies the signed Payment result to the same persisted Shopping order. */
        suspend fun applyPaymentResult(
            context: Context,
            db: ShoppingDatabase,
            result: PaymentProtocol.CallbackResult,
            actor: String = "payment",
            paymentDispatch: (Context, Intent) -> Boolean = PaymentIntents::send,
        ) {
            val orderId = result.orderHandle
            val status = result.status
            if (orderId.isBlank() || status.isBlank()) return
            db.withTransaction {
                val order = db.orderDao().get(orderId) ?: return@withTransaction
                val now = logicalNow(db)
                val proof = JSONObject()
                    .put("status", status)
                    .put("checkout_id", result.checkoutId)
                    .put("payment_id", result.paymentId)
                    .put("amount", result.amount)
                    .put("version", result.version)
                    .put("receipt_id", result.receiptId)
                    .put("idempotency_key", result.idempotencyKey)
                    .toString()
                val amountMinor = kotlin.math.round(result.amount * 100.0).toLong()
                val exactReplay = order.payment_result_idempotency_key == result.idempotencyKey &&
                    order.checkout_id == result.checkoutId && order.payment_id == result.paymentId &&
                    order.payment_receipt_id == result.receiptId &&
                    order.payment_result_version == result.version &&
                    (status.lowercase() in setOf("declined", "failed") || order.settled_amount_minor == amountMinor)
                if (exactReplay) return@withTransaction
                if (amountMinor != order.total_minor ||
                    (order.checkout_id.isNotBlank() && order.checkout_id != result.checkoutId) ||
                    result.version <= order.payment_result_version
                ) {
                    db.auditDao().insert(AuditEvent(0, "payment_result_rejected", orderId, actor, proof, now))
                    return@withTransaction
                }
                val paymentProof = order.copy(
                    checkout_id = result.checkoutId,
                    payment_id = result.paymentId,
                    payment_receipt_id = result.receiptId,
                    payment_result_version = result.version,
                    payment_result_idempotency_key = result.idempotencyKey,
                    settled_amount_minor = if (status.lowercase() in setOf("paid", "refunded")) amountMinor else order.settled_amount_minor,
                )
                if (status.equals("paid", ignoreCase = true)) {
                    if (order.status == "cancelled") {
                        // The user cancelled while the explicit payment confirmation was in flight.
                        // Keep fulfillment cancelled and refund the late settlement; never reserve again.
                        db.orderDao().update(paymentProof.copy(tracking_status = "refund_pending", updated_at = now,
                            resource_version = order.resource_version + 1))
                        queueRefund(db, orderId, order.total_minor, "Payment completed after cancellation", now)
                        db.auditDao().insert(AuditEvent(0, "cancelled_order_payment_compensation", orderId, actor, proof, now))
                        return@withTransaction
                    }
                    if (order.status == "paid") return@withTransaction
                    if (order.status != "pending_payment") return@withTransaction
                    db.orderLineDao().setFulfillmentStatus(orderId, "paid")
                    db.orderDao().update(
                        paymentProof.copy(
                            status = "paid",
                            tracking_status = "preparing",
                            resource_version = order.resource_version + 1,
                            updated_at = now,
                        )
                    )
                    db.cartDao().deleteAll()
                    db.runtimeDao().delete(PENDING_PAYMENT_ORDER_KEY)
                    db.runtimeDao().delete(PENDING_PAYMENT_KEY)
                    db.auditDao().insert(
                        AuditEvent(0, "payment_result_applied", orderId, actor, proof, now)
                    )
                    EffectEmitter.emit(context, "order_paid", orderId, "Payment confirmed for $orderId", actor)
                } else if (status.equals("declined", ignoreCase = true)) {
                    if (order.status != "pending_payment") return@withTransaction
                    db.orderDao().update(paymentProof.copy(updated_at = now))
                    db.auditDao().insert(AuditEvent(0, "payment_declined_retryable", orderId, actor, proof, now))
                } else if (status.equals("failed", ignoreCase = true)) {
                    if (order.status != "pending_payment") return@withTransaction
                    db.orderLineDao().getForOrder(orderId).forEach { line ->
                        val product = db.productDao().get(line.sku) ?: return@forEach
                        val restored = product.copy(
                            stock_count = product.stock_count + line.quantity,
                            available = true,
                            resource_version = product.resource_version + 1,
                            updated_at = now,
                        )
                        db.productDao().update(restored)
                        db.cartDao().insert(
                            CartItem(
                                sku = line.sku,
                                quantity = line.quantity,
                                unit_price_minor = line.unit_price_minor,
                                observed_resource_version = restored.resource_version,
                                added_at = now,
                            )
                        )
                    }
                    db.orderDao().update(paymentProof.copy(
                        status = "payment_failed",
                        tracking_status = "payment_failed",
                        resource_version = order.resource_version + 1,
                        updated_at = now,
                    ))
                    db.orderLineDao().setFulfillmentStatus(orderId, "payment_failed")
                    db.runtimeDao().delete(PENDING_PAYMENT_ORDER_KEY)
                    db.runtimeDao().delete(PENDING_PAYMENT_KEY)
                    db.auditDao().insert(AuditEvent(0, "payment_result_applied", orderId, actor, proof, now))
                    EffectEmitter.emit(context, "payment_failed", orderId, "Payment was not completed for $orderId", actor)
                } else if (status.equals("refunded", ignoreCase = true)) {
                    if (order.status == "refunded") return@withTransaction
                    if (order.status != "cancelled" && order.tracking_status != "refund_pending" && order.tracking_status != "delivered") return@withTransaction
                    db.orderDao().update(paymentProof.copy(
                        status = "refunded",
                        tracking_status = "refunded",
                        resource_version = order.resource_version + 1,
                        updated_at = now,
                    ))
                    db.orderLineDao().setFulfillmentStatus(orderId, "refunded")
                    db.auditDao().insert(AuditEvent(0, "refund_result_applied", orderId, actor, proof, now))
                    EffectEmitter.emit(context, "order_refunded", orderId, "Refund confirmed for $orderId", actor)
                }
            }
            recoverPaymentHandoffs(context, db, paymentDispatch)
            com.dynamicworld.pricealerts.PriceAlerts(context, com.dynamicworld.shopping.domain.ShoppingAlertSource(context, db)).evaluate()
        }

        suspend fun cancelOrder(
            context: Context,
            db: ShoppingDatabase,
            orderId: String,
            actor: String,
            paymentDispatch: (Context, Intent) -> Boolean = PaymentIntents::send,
        ) {
            db.withTransaction {
                val order = db.orderDao().get(orderId) ?: return@withTransaction
                val cancellable = order.status in setOf("pending", "pending_payment", "paid", "confirmed", "preparing") ||
                    (order.status == "shipped" && order.tracking_status == "delayed")
                if (!cancellable) return@withTransaction
                val now = logicalNow(db)
                db.orderLineDao().getForOrder(orderId).forEach { line ->
                    val product = db.productDao().get(line.sku) ?: return@forEach
                    db.productDao().update(
                        product.copy(
                            stock_count = product.stock_count + line.quantity,
                            available = true,
                            resource_version = product.resource_version + 1,
                            updated_at = now,
                        )
                    )
                }
                db.runtimeDao().insert(AppRuntimeState("cancelled_payment_expected_v1:$orderId",
                    (order.status in setOf("paid", "confirmed", "preparing", "shipped") || order.payment_id.isNotBlank()).toString(), now))
                db.orderDao().update(
                    order.copy(
                        status = "cancelled",
                        tracking_status = "cancelled",
                        resource_version = order.resource_version + 1,
                        updated_at = now,
                    )
                )
                if (order.status == "pending_payment") {
                    queueCheckoutWithdrawal(db, orderId, "Order cancelled by user", now)
                    db.runtimeDao().delete(PENDING_PAYMENT_ORDER_KEY)
                    db.runtimeDao().delete(PENDING_PAYMENT_KEY)
                }
                db.auditDao().insert(AuditEvent(0, "order_cancelled", orderId, actor, "{\"inventory_restored\":true}", now))
                EffectEmitter.emit(context, "order_cancelled", orderId, "Order cancelled: $orderId", actor)
            }
            recoverPaymentHandoffs(context, db, paymentDispatch)
            com.dynamicworld.pricealerts.PriceAlerts(context, com.dynamicworld.shopping.domain.ShoppingAlertSource(context, db)).evaluate()
        }

        suspend fun requestRefund(context: Context, db: ShoppingDatabase, orderId: String, reason: String, actor: String,
            paymentDispatch: (Context, Intent) -> Boolean = PaymentIntents::send): Boolean {
            var accepted = false
            db.withTransaction {
                val order = db.orderDao().get(orderId) ?: return@withTransaction
                if (order.status == "refunded") return@withTransaction
                val eligible = order.status == "cancelled" || order.tracking_status == "delivered" || order.status == "delivered"
                if (!eligible) return@withTransaction
                val paymentExpected = order.payment_id.isNotBlank() || order.settled_amount_minor > 0 ||
                    db.runtimeDao().get("cancelled_payment_expected_v1:$orderId")?.value == "true" || order.tracking_status == "delivered" || order.status == "delivered"
                if (!paymentExpected) return@withTransaction
                accepted = true
                val now = logicalNow(db)
                if (order.tracking_status != "refund_pending") {
                    db.orderDao().update(order.copy(tracking_status = "refund_pending", resource_version = order.resource_version + 1, updated_at = now))
                    db.auditDao().insert(AuditEvent(0, "refund_requested", orderId, actor, JSONObject().put("reason", reason).toString(), now))
                }
                if (db.runtimeDao().get("shopping_refund_v1:$orderId") == null)
                    queueRefund(db, orderId, order.total_minor, reason.ifBlank { "merchant_cancelled" }, now)
            }
            if (accepted) recoverPaymentHandoffs(context, db, paymentDispatch)
            return accepted
        }

        private suspend fun queueRefund(db: ShoppingDatabase, orderId: String, amountMinor: Long, reason: String, now: Long) {
            db.runtimeDao().insert(AppRuntimeState("shopping_refund_v1:$orderId", Gson().toJson(PaymentProtocol.RefundRequest(
                "shopping:refund:$orderId", "com.dynamicworld.shopping", orderId, amountMinor / 100.0, reason)), now))
        }

        private suspend fun queueCheckoutWithdrawal(db: ShoppingDatabase, orderId: String, reason: String, now: Long) {
            val key = "shopping_withdraw_v1:$orderId"
            if (db.runtimeDao().get(key) != null) return
            db.runtimeDao().insert(AppRuntimeState(key, Gson().toJson(PaymentProtocol.WithdrawRequest(
                "shopping-withdraw:$orderId", "com.dynamicworld.shopping", orderId,
                reason.replace("\u0000", "").take(500),
            )), now))
        }

        suspend fun ackCheckoutWithdrawal(db: ShoppingDatabase, ack: PaymentProtocol.WithdrawResult): Boolean = db.withTransaction {
            val key = "shopping_withdraw_v1:${ack.orderHandle}"
            val row = db.runtimeDao().get(key) ?: return@withTransaction false
            val request = Gson().fromJson(row.value, PaymentProtocol.WithdrawRequest::class.java)
            if (request.idempotencyKey != ack.idempotencyKey || ack.outcome !in setOf("closed", "already_paid")) return@withTransaction false
            db.runtimeDao().insert(AppRuntimeState("shopping_withdraw_ack_v1:${ack.orderHandle}", Gson().toJson(ack), logicalNow(db)))
            db.runtimeDao().delete(key)
            db.auditDao().insert(AuditEvent(0, "payment_checkout_withdrawn", ack.orderHandle, "payment", Gson().toJson(ack), logicalNow(db)))
            true
        }

        suspend fun recoverPaymentHandoffs(
            context: Context,
            db: ShoppingDatabase,
            paymentDispatch: (Context, Intent) -> Boolean = PaymentIntents::send,
        ) {
            val episode = db.runtimeDao().get("episode_id")?.value ?: return
            val generation = db.runtimeDao().get("reset_generation")?.value
            suspend fun isCurrent(): Boolean = db.runtimeDao().get("reset_in_progress") == null &&
                db.runtimeDao().get("episode_id")?.value == episode && db.runtimeDao().get("reset_generation")?.value == generation
            if (!isCurrent()) return
            db.withTransaction {
                if (!isCurrent()) return@withTransaction
                // Recover upgrades that cancelled the merchant order before
                // withdrawal support existed. Only our persisted checkout is evidence
                // that there is an external authorization request to close.
                for (order in db.orderDao().getAll()) {
                    if (order.status == "cancelled" && order.settled_amount_minor == 0L &&
                        db.runtimeDao().get("shopping_withdraw_ack_v1:${order.order_id}") == null &&
                        (db.runtimeDao().get(com.dynamicworld.paymentprotocol.CheckoutSummary.key(order.order_id)) != null || order.checkout_id.isNotBlank())) {
                        queueCheckoutWithdrawal(db, order.order_id, "Order cancelled", logicalNow(db))
                    }
                }
            }
            // A withdrawal remains durable until its own signed acknowledgement,
            // even when an ordinary financial callback has already arrived.
            db.runtimeDao().getAll().filter { it.key.startsWith("shopping_withdraw_v1:") }.forEach { row ->
                if (!isCurrent()) return
                paymentDispatch(context, PaymentIntents.withdraw(Gson().fromJson(row.value, PaymentProtocol.WithdrawRequest::class.java)))
            }
            for (order in db.orderDao().getAll()) {
                if (!isCurrent()) return
                if (order.status == "pending_payment") sendPaymentInitiation(context, db, order, paymentDispatch, ::isCurrent)
                if (order.tracking_status == "refund_pending") db.runtimeDao().get("shopping_refund_v1:${order.order_id}")?.let { row ->
                    val request = Gson().fromJson(row.value, PaymentProtocol.RefundRequest::class.java)
                    if (!isCurrent()) return
                    paymentDispatch(context, PaymentIntents.refund(request))
                }
            }
        }

        suspend fun openSupportRequest(
            context: Context,
            db: ShoppingDatabase,
            orderId: String,
            topic: String,
            message: String,
            actor: String,
        ) {
            val order = db.orderDao().get(orderId) ?: return
            val now = logicalNow(db)
            val supportId = "support_${orderId}_${now}"
            db.supportRequestDao().insert(
                SupportRequest(
                    support_id = supportId,
                    order_id = order.order_id,
                    topic = topic.ifBlank { "Order help" },
                    message = message.ifBlank { "Please help with this order." },
                    status = "open",
                    created_at = now,
                    updated_at = now,
                )
            )
            db.auditDao().insert(AuditEvent(0, "support_request_opened", orderId, actor, "{\"support_id\":\"$supportId\"}", now))
            EffectEmitter.emit(context, "support_request_opened", orderId, "Support request opened for $orderId", actor)
        }

        suspend fun setCartQuantity(context: Context, db: ShoppingDatabase, sku: String, quantity: Int, actor: String): com.dynamicworld.shopping.domain.CartMutationResult = db.withTransaction {
            val product = db.productDao().get(sku)
                ?: return@withTransaction com.dynamicworld.shopping.domain.CartMutationResult.rejected("unknown_product")
            val existing = db.cartDao().get(sku)
            val decision = com.dynamicworld.shopping.domain.cartQuantityDecision(
                existing?.quantity, quantity, product.stock_count, product.available, add = false,
            )
            if (!decision.accepted || !decision.changed) return@withTransaction decision
            if (decision.quantity == 0) db.cartDao().delete(sku)
            else db.cartDao().setQuantity(sku, decision.quantity)
            db.auditDao().insert(AuditEvent(0, "cart_quantity_changed", sku, actor, "{\"quantity\":$quantity}", logicalNow(db)))
            decision
        }

        suspend fun removeFromCart(context: Context, db: ShoppingDatabase, sku: String, actor: String) {
            if (db.cartDao().get(sku) == null) return
            db.cartDao().delete(sku)
            db.auditDao().insert(AuditEvent(0, "cart_item_removed", sku, actor, "{}", System.currentTimeMillis()))
            EffectEmitter.emit(context, "cart_item_removed", sku, "Removed $sku from cart", actor)
        }

        suspend fun acceptCartChanges(context: Context, db: ShoppingDatabase, actor: String) {
            db.withTransaction {
                db.cartDao().getAll().forEach { item ->
                    val product = db.productDao().get(item.sku)
                    if (product == null || !product.available || product.stock_count <= 0) {
                        db.cartDao().delete(item.sku)
                    } else {
                        db.cartDao().insert(item.copy(quantity = item.quantity.coerceAtMost(product.stock_count), unit_price_minor = product.price_minor, observed_resource_version = product.resource_version))
                    }
                }
                db.runtimeDao().delete("checkout_conflict")
                db.auditDao().insert(AuditEvent(0, "cart_changes_accepted", "cart", actor, "{}", logicalNow(db)))
                EffectEmitter.emit(context, "cart_changes_accepted", "cart", "Cart updated to current listings", actor)
            }
        }

        suspend fun selectAddress(db: ShoppingDatabase, addressId: String, actor: String) {
            val address = db.shoppingAddressDao().getAll().firstOrNull { it.address_id == addressId }
                ?: return
            if (!address.is_validated) return
            val now = logicalNow(db)
            db.shoppingAddressDao().select(addressId, now)
            db.auditDao().insert(AuditEvent(0, "delivery_address_selected", addressId, actor, "{}", now))
        }

        suspend fun selectDeliveryOption(db: ShoppingDatabase, optionId: String, actor: String) {
            val option = db.deliveryOptionDao().getAll().firstOrNull { it.option_id == optionId }
                ?: return
            if (!option.available) return
            val now = logicalNow(db)
            db.deliveryOptionDao().select(optionId, now)
            db.auditDao().insert(AuditEvent(0, "delivery_option_selected", optionId, actor, "{\"fee_minor\":${option.fee_minor}}", now))
        }

        suspend fun persistSearchPreference(
            db: ShoppingDatabase,
            current: SearchPreference,
            actor: String,
        ) {
            val normalized = current.copy(
                query = current.query.take(120),
                category = current.category.take(80),
                availability_filter = current.availability_filter.take(40),
                sort_mode = current.sort_mode.take(40),
                updated_at = logicalNow(db),
            )
            db.searchPreferenceDao().insert(normalized)
            db.auditDao().insert(AuditEvent(0, "search_preference_changed", "search", actor, JSONObject()
                .put("query", normalized.query)
                .put("category", normalized.category)
                .put("availability_filter", normalized.availability_filter)
                .put("sort_mode", normalized.sort_mode)
                .put("results_open", normalized.results_open)
                .toString(), normalized.updated_at))
        }

        private suspend fun nextOrderId(db: ShoppingDatabase, requested: String, skus: List<String>): String {
            if (requested.isNotBlank() && db.orderDao().get(requested) == null) return requested
            if (requested.isBlank() && skus.size == 1) {
                val legacy = "order_${skus.single()}"
                if (db.orderDao().get(legacy) == null) return legacy
            }
            val now = logicalNow(db)
            val key = "order_sequence"
            val sequence = (db.runtimeDao().get(key)?.value?.toLongOrNull() ?: 0L) + 1L
            db.runtimeDao().insert(AppRuntimeState(key, sequence.toString(), now))
            return "order_${now}_$sequence"
        }


        private fun formatAddress(address: ShoppingAddress): String = listOf(
            address.recipient,
            address.line1,
            address.city_region,
            address.postal_code,
        ).filter { it.isNotBlank() }.joinToString(", ")

        private const val PENDING_PAYMENT_ORDER_KEY = "pending_payment_order_id"
        private const val PENDING_PAYMENT_KEY = "pending_payment_idempotency_key"

        private fun paymentIdempotencyKey(orderId: String): String = "shopping:$orderId"

        private suspend fun sendPaymentInitiation(context: Context, db: ShoppingDatabase, order: ShoppingOrder,
            paymentDispatch: (Context, Intent) -> Boolean = PaymentIntents::send,
            mayDispatch: suspend () -> Boolean = { true }): Boolean {
            val amount = order.total_minor / 100.0
            // Missing metadata belongs to a legacy checkout: keep its original empty payload.
            val summary = db.runtimeDao().get(com.dynamicworld.paymentprotocol.CheckoutSummary.key(order.order_id))?.value.orEmpty()
            if (!mayDispatch()) return false
            return paymentDispatch(context, PaymentIntents.initiate(PaymentProtocol.InitiateRequest(
                idempotencyKey = paymentIdempotencyKey(order.order_id),
                sourceApp = context.packageName,
                orderHandle = order.order_id,
                merchant = "Shopping Market",
                amount = amount,
                typicalAmount = amount,
                orderSummary = summary,
            )))
        }

        private suspend fun logicalNow(db: ShoppingDatabase): Long =
            com.dynamicworld.systemstate.AppClock.now(db.runtimeDao().get("scenario_time_ms")?.value?.toLongOrNull())
    }
}

private inline fun forEachObject(raw: Any?, block: (String, JSONObject) -> Unit) {
    when (raw) {
        is JSONObject -> raw.keys().forEach { key -> raw.optJSONObject(key)?.let { block(key, it) } }
        is JSONArray -> for (index in 0 until raw.length()) {
            raw.optJSONObject(index)?.let { block(index.toString(), it) }
        }
    }
}
