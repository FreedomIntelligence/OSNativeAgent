package com.dynamicworld.shopping.domain

import com.dynamicworld.paymentprotocol.CheckoutSummary
import com.dynamicworld.shopping.database.ShoppingOrder

/** Product/variant quantities, shipping and destination already saved on this order. */
data class ShoppingCheckoutLine(
    val title: String,
    val brand: String,
    val variant: String,
    val quantity: Int,
    val unitPriceMinor: Long,
)

fun shoppingCheckoutSummary(order: ShoppingOrder, items: List<ShoppingCheckoutLine>): String = CheckoutSummary.lines(
    items.joinToString("\n") { item ->
        listOf(item.brand, item.title, item.variant).filter(String::isNotBlank).joinToString(" · ") +
            " ×${item.quantity} · ${CheckoutSummary.usdMinor(item.unitPriceMinor)} each"
    },
    "Delivery: ${order.delivery_option_snapshot} · ${CheckoutSummary.usdMinor(order.delivery_fee_minor)}",
    "Deliver to: ${order.delivery_address_snapshot}",
    "Total: ${CheckoutSummary.usdMinor(order.total_minor)}",
)
