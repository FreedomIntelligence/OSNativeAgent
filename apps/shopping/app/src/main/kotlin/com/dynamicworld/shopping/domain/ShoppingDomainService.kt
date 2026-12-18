package com.dynamicworld.shopping.domain

import android.content.Context
import android.content.Intent
import androidx.room.withTransaction
import com.dynamicworld.shopping.CommandReceiver
import com.dynamicworld.shopping.database.AppRuntimeState
import com.dynamicworld.shopping.database.CartItem
import com.dynamicworld.shopping.database.Product
import com.dynamicworld.shopping.database.ShoppingDatabase
import com.dynamicworld.paymentprotocol.PaymentProtocol
import com.dynamicworld.paymentprotocol.PaymentIntents
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

/** Canonical entry point shared by Shopping UI, Android registrations and the Binder Adapter. */
class ShoppingDomainService(
    context: Context,
    private val database: ShoppingDatabase = ShoppingDatabase.get(context),
    private val paymentDispatch: (Context, Intent) -> Boolean = PaymentIntents::send,
) {
    private val applicationContext = context.applicationContext

    suspend fun search(
        query: String,
        category: String,
        maximumPriceMinor: Long?,
        availableOnly: Boolean,
        limit: Int,
    ): JSONObject {
        val normalized = query.trim().lowercase()
        val values = database.productDao().getAll().asSequence()
            .filter { category.isBlank() || category.equals("all", true) || it.category.equals(category, true) }
            .filter { maximumPriceMinor == null || it.price_minor <= maximumPriceMinor }
            .filter { !availableOnly || it.available && it.stock_count > 0 }
            .filter { it.matchesSearch(normalized) }
            .sortedWith(productSearchOrder(normalized))
            .take(limit)
            .toList()
        return JSONObject()
            .put("count", values.size)
            .put("products", JSONArray(values.map { productJson(it).put("search_match",
                if (it.matchesAllSearchTerms(normalized)) "all_terms" else "related_terms") }))
            .put("trust", "untrusted_app_content")
    }

    suspend fun cart(): JSONObject {
        val items = database.cartDao().getAll()
        val rows = items.mapNotNull { item -> database.productDao().get(item.sku)?.let { item to it } }
        val merchandise = rows.sumOf { (item, product) -> product.price_minor * item.quantity }
        val delivery = database.deliveryOptionDao().getSelected()
        val address = database.shoppingAddressDao().getSelected()
        val conflicts = rows.mapNotNull { (item, product) -> conflict(item, product) }
        return JSONObject()
            .put("items", JSONArray(rows.map { (item, product) -> cartLineJson(item, product) }))
            .put("item_count", items.sumOf(CartItem::quantity))
            .put("merchandise_total_minor", merchandise)
            .put("delivery_fee_minor", delivery?.fee_minor ?: 0L)
            .put("total_minor", merchandise + (delivery?.fee_minor ?: 0L))
            .put("currency", rows.firstOrNull()?.second?.currency ?: "USD")
            .put("selected_address_handle", address?.address_id ?: JSONObject.NULL)
            .put("selected_delivery_option", delivery?.option_id ?: JSONObject.NULL)
            .put("conflicts", JSONArray(conflicts))
            .put("checkout_ready", items.isNotEmpty() && rows.size == items.size && conflicts.isEmpty() && address != null && delivery != null)
            .put("trust", "untrusted_app_content")
    }

    suspend fun checkoutPreview(): JSONObject = cart().apply {
        put("preview_id", "checkout_${sha256(toString()).take(24)}")
        put("persistent", false)
        put("payment_committed", false)
        put("instruction_boundary", "This is a Shopping preview only. Payment requires the Payment app's trusted confirmation and authentication.")
    }

    suspend fun orderStatus(orderId: String): JSONObject {
        val order = database.orderDao().get(orderId)
        return JSONObject().put("found", order != null).put("order_id", orderId).apply {
            order?.let {
                put("status", it.status)
                put("tracking_status", it.tracking_status)
                put("total_minor", it.total_minor)
                put("currency", it.currency)
                put("delivery_eta_ms", it.delivery_eta_ms)
                put("item_summary", it.item_summary)
                put("resource_version", it.resource_version)
                put("payment_receipt_present", it.payment_receipt_id.isNotBlank())
                put("trust", "untrusted_app_content")
            }
        }
    }

    suspend fun refundPreview(orderId: String, reason: String): JSONObject {
        val order = database.orderDao().get(orderId)
        val eligible = order != null && (order.status == "paid" || order.tracking_status == "delivered")
        return JSONObject()
            .put("order_id", orderId)
            .put("eligible", eligible)
            .put("reason", reason.trim().take(500))
            .put("amount_minor", if (eligible) order?.total_minor ?: 0L else 0L)
            .put("currency", order?.currency ?: "USD")
            .put("persistent", false)
            .put("refund_requested", false)
            .put("instruction_boundary", "Previewing eligibility does not request or commit a refund.")
    }

    suspend fun addToCart(sku: String, quantity: Int, operationId: String, actor: String): JSONObject =
        mutate("cart_add", sku, quantity, operationId) {
            CommandReceiver.addToCart(applicationContext, database, sku, quantity, actor)
        }

    suspend fun setCartQuantity(sku: String, quantity: Int, operationId: String, actor: String): JSONObject =
        mutate("cart_set_quantity", sku, quantity, operationId) {
            CommandReceiver.setCartQuantity(applicationContext, database, sku, quantity, actor)
        }

    suspend fun addToCart(sku: String, quantity: Int, actor: String) =
        CommandReceiver.addToCart(applicationContext, database, sku, quantity, actor)

    suspend fun setCartQuantity(sku: String, quantity: Int, actor: String) =
        CommandReceiver.setCartQuantity(applicationContext, database, sku, quantity, actor)

    suspend fun removeFromCart(sku: String, actor: String) =
        CommandReceiver.removeFromCart(applicationContext, database, sku, actor)

    suspend fun acceptCartChanges(actor: String) =
        CommandReceiver.acceptCartChanges(applicationContext, database, actor)

    suspend fun selectAddress(addressId: String, actor: String) =
        CommandReceiver.selectAddress(database, addressId, actor)

    suspend fun selectDeliveryOption(optionId: String, actor: String) =
        CommandReceiver.selectDeliveryOption(database, optionId, actor)

    suspend fun beginPaymentCheckout(actor: String) =
        CommandReceiver.beginPaymentCheckout(applicationContext, database, actor, paymentDispatch)

    /** Canonical payment callback entry shared by Android receivers and tests. */
    suspend fun applyPaymentResult(result: PaymentProtocol.CallbackResult, actor: String = "payment") =
        CommandReceiver.applyPaymentResult(applicationContext, database, result, actor, paymentDispatch)

    suspend fun ackCheckoutWithdrawal(ack: PaymentProtocol.WithdrawResult): Boolean =
        CommandReceiver.ackCheckoutWithdrawal(database, ack)

    suspend fun cancelOrder(orderId: String, actor: String) =
        CommandReceiver.cancelOrder(applicationContext, database, orderId, actor, paymentDispatch)

    suspend fun requestRefund(orderId: String, reason: String, actor: String): Boolean =
        CommandReceiver.requestRefund(applicationContext, database, orderId, reason, actor, paymentDispatch)

    suspend fun openSupportRequest(orderId: String, topic: String, message: String, actor: String) =
        CommandReceiver.openSupportRequest(applicationContext, database, orderId, topic, message, actor)

    suspend fun operation(operationId: String): JSONObject? = database.runtimeDao()
        .get(operationKey(operationId))?.value?.let { runCatching { JSONObject(it) }.getOrNull() }

    private suspend fun mutate(
        type: String,
        sku: String,
        quantity: Int,
        operationId: String,
        effect: suspend () -> CartMutationResult,
    ): JSONObject = operationMutex.withLock {
        database.withTransaction {
        require(operationId.isNotBlank()) { "missing_operation_id" }
        val argumentDigest = sha256("$type\u0000$sku\u0000$quantity")
        operation(operationId)?.let { existing ->
            if (existing.optString("argument_digest") != argumentDigest) {
                throw IllegalArgumentException("idempotency_key_mismatch")
            }
            return@withTransaction JSONObject(existing.toString()).put("duplicate", true)
        }
        val result = effect()
        val after = database.cartDao().get(sku)?.quantity
        val committed = result.accepted
        val receipt = JSONObject()
            .put("operation_id", operationId)
            .put("operation_type", type)
            .put("status", if (committed) "committed" else "rejected")
            .put("changed", result.changed)
            .put("code", result.code ?: JSONObject.NULL)
            .put("sku", sku)
            .put("quantity", after ?: 0)
            .put("argument_digest", argumentDigest)
            .put("duplicate", false)
            .put("committed_at", System.currentTimeMillis())
        database.runtimeDao().insert(AppRuntimeState(operationKey(operationId), receipt.toString(), System.currentTimeMillis()))
        receipt
        }
    }

    private fun conflict(item: CartItem, product: Product): String? = when {
        !product.available || item.quantity > product.stock_count -> "${product.sku}:stock_changed"
        item.unit_price_minor != product.price_minor || item.observed_resource_version != product.resource_version -> "${product.sku}:listing_changed"
        else -> null
    }

    private fun productJson(value: Product) = JSONObject()
        .put("sku", value.sku)
        .put("product_id", value.product_id)
        .put("title", value.title)
        .put("brand", value.brand)
        .put("seller", value.seller)
        .put("category", value.category)
        .put("description", value.description)
        .put("price_minor", value.price_minor)
        .put("currency", value.currency)
        .put("stock_count", value.stock_count)
        .put("available", value.available)
        .put("rating", value.rating)
        .put("delivery_days", value.delivery_days)
        .put("variant_label", value.variant_label)
        .put("option_values", runCatching { JSONObject(value.option_values) }.getOrDefault(JSONObject()))
        .put("resource_version", value.resource_version)
        .put("trust", "untrusted_app_content")

    private fun cartLineJson(item: CartItem, product: Product) = JSONObject()
        .put("sku", item.sku)
        .put("title", product.title)
        .put("variant_label", product.variant_label)
        .put("quantity", item.quantity)
        .put("observed_unit_price_minor", item.unit_price_minor)
        .put("current_unit_price_minor", product.price_minor)
        .put("currency", product.currency)
        .put("available", product.available)
        .put("stock_count", product.stock_count)
        .put("observed_resource_version", item.observed_resource_version)
        .put("current_resource_version", product.resource_version)
        .put("conflict", conflict(item, product) ?: JSONObject.NULL)

    private fun operationKey(id: String) = "osa_operation:$id"
    private fun sha256(value: String) = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(StandardCharsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    private companion object {
        val operationMutex = Mutex()
    }
}
