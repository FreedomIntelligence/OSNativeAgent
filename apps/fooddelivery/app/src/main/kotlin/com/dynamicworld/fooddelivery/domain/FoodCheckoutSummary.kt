package com.dynamicworld.fooddelivery.domain

import com.dynamicworld.fooddelivery.database.entities.Order
import com.dynamicworld.paymentprotocol.CheckoutSummary
import java.time.ZoneId

data class FoodCheckoutLine(val title: String, val quantity: Int, val unitPrice: Double, val instructions: String)

/** Built from the accepted menu/order facts in the order-creation transaction. */
fun foodCheckoutSummary(order: Order, merchant: String, items: List<FoodCheckoutLine>, zone: ZoneId): String = CheckoutSummary.lines(
    merchant,
    items.joinToString("\n") { item ->
        "${item.title} ×${item.quantity} · ${CheckoutSummary.usd(item.unitPrice)} each" +
            item.instructions.takeIf(String::isNotBlank)?.let { " · $it" }.orEmpty()
    },
    "Subtotal: ${CheckoutSummary.usd(order.subtotal)}",
    "Delivery: ${CheckoutSummary.usd(order.delivery_fee)} · Tax: ${CheckoutSummary.usd(order.tax)} · Tip: ${CheckoutSummary.usd(order.tip)}",
    "Deliver to: ${order.delivery_address}",
    order.delivery_instructions.takeIf(String::isNotBlank)?.let { "Delivery instructions: $it" }.orEmpty(),
    if (order.estimated_delivery_start_at > 0 && order.estimated_delivery_end_at > 0)
        "Estimated delivery: ${CheckoutSummary.time(order.estimated_delivery_start_at, zone)} to ${CheckoutSummary.time(order.estimated_delivery_end_at, zone)}"
    else "",
    "Total: ${CheckoutSummary.usd(order.total)}",
)
