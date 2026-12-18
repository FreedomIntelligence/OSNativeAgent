package com.dynamicworld.shopping.domain

import java.math.BigDecimal

/** The current signed Payments protocol settles USD; never reinterpret another currency. */
fun shoppingCurrencyConflict(currencies: Collection<String>): String? = when {
    currencies.distinct().size > 1 -> "Items use different currencies. Check out one currency at a time."
    currencies.any { it != "USD" } -> "Payments currently supports USD only. This item's currency cannot be checked out."
    else -> null
}

fun shoppingMoney(minor: Long, currency: String = "USD"): String =
    (if (currency == "USD") "$" else "$currency ") + BigDecimal.valueOf(minor, 2).toPlainString()
