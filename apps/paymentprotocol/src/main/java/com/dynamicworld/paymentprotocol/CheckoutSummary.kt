package com.dynamicworld.paymentprotocol

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Public order facts, frozen by the source App in the order-creation transaction. */
object CheckoutSummary {
    fun key(orderHandle: String): String = "payment_checkout_summary:$orderHandle"
    fun merchantKey(orderHandle: String): String = "payment_checkout_merchant:$orderHandle"

    fun lines(vararg facts: String): String = facts.filter(String::isNotBlank).joinToString("\n").also {
        // Do not silently drop an item, destination or condition to fit the wire limit.
        require(it.length <= 2000 && '\u0000' !in it) { "invalid_checkout_details" }
    }

    fun usd(amount: Double): String = "USD " + BigDecimal.valueOf(amount)
        .setScale(2, RoundingMode.HALF_UP).toPlainString()

    fun usdMinor(amount: Long): String = "USD " + BigDecimal.valueOf(amount, 2).toPlainString()

    fun time(epochMs: Long, zone: ZoneId): String = DateTimeFormatter.ISO_OFFSET_DATE_TIME
        .format(Instant.ofEpochMilli(epochMs).atZone(zone))
}
