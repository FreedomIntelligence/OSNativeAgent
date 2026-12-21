package com.dynamicworld.shopping.domain

import com.dynamicworld.shopping.database.DeliveryOption
import java.text.NumberFormat
import java.util.Currency
import java.util.Locale

/** Uses the same live selected delivery option as checkout; never assumes missing fees are zero. */
fun productDeliveryFee(options: List<DeliveryOption>, currency: String): String {
    if (currency != "USD") return "Delivery is available for USD checkout only"
    val selected = options.firstOrNull { it.is_selected && it.available }
        ?: return "Choose a delivery option at checkout to see the fee"
    val fee = if (selected.fee_minor == 0L) "Free delivery" else {
        val format = NumberFormat.getCurrencyInstance(Locale.US).apply { this.currency = Currency.getInstance(currency) }
        "Delivery ${format.format(java.math.BigDecimal.valueOf(selected.fee_minor, 2))} per order"
    }
    return "${selected.label} · $fee"
}
