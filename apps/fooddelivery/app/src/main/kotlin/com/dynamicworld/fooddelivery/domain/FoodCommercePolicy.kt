package com.dynamicworld.fooddelivery.domain

import java.math.BigDecimal
import java.math.RoundingMode

/** Pure validation for exogenous commerce and payment facts. */
object FoodCommercePolicy {
    private val TAX_RATE = BigDecimal("0.08")
    const val PAYMENT_PACKAGE = "com.dynamicworld.payment"

    fun validPrice(price: Double): Boolean = price.isFinite() && price >= 0.0
    fun validStock(stock: Int): Boolean = stock >= 0

    fun trustedPaymentSender(platformApi: Int, packageName: String?): Boolean =
        platformApi >= 34 && packageName == PAYMENT_PACKAGE

    fun subtotal(lines: Iterable<Pair<Double, Int>>): Double = currency(
        lines.fold(BigDecimal.ZERO) { total, (price, quantity) ->
            require(validPrice(price) && quantity > 0) { "invalid_order_line" }
            total + BigDecimal.valueOf(price).multiply(BigDecimal.valueOf(quantity.toLong()))
        }
    )

    fun tax(subtotal: Double): Double {
        require(validPrice(subtotal)) { "invalid_subtotal" }
        return currency(BigDecimal.valueOf(subtotal).multiply(TAX_RATE))
    }

    fun tip(subtotal: Double, percent: Int): Double {
        require(validPrice(subtotal) && percent in setOf(0, 10, 15, 20)) { "invalid_tip" }
        return currency(BigDecimal.valueOf(subtotal)
            .multiply(BigDecimal.valueOf(percent.toLong()))
            .divide(BigDecimal("100")))
    }

    fun total(subtotal: Double, deliveryFee: Double, tip: Double = 0.0): Double {
        require(validPrice(subtotal) && validPrice(deliveryFee) && validPrice(tip)) { "invalid_order_total" }
        return currency(BigDecimal.valueOf(subtotal)
            .add(BigDecimal.valueOf(deliveryFee))
            .add(BigDecimal.valueOf(tip))
            .add(BigDecimal.valueOf(tax(subtotal))))
    }

    fun paymentTarget(status: String): String? = when (status.trim().lowercase()) {
        "approved", "paid", "succeeded", "success" -> FoodOrderPolicy.CONFIRMED
        "declined" -> FoodOrderPolicy.PENDING_PAYMENT
        "failed", "expired", "cancelled", "canceled" -> FoodOrderPolicy.CANCELLED
        "refunded" -> FoodOrderPolicy.REFUNDED
        else -> null
    }

    fun normalizedWorldType(type: String): String? = when (type.trim().lowercase()) {
        "menu_price_changed", "price_changed", "price_change" -> "menu_price_changed"
        "menu_stock_changed", "stock_changed", "stock_change" -> "menu_stock_changed"
        "order_status_changed", "order_status", "status_changed" -> "order_status_changed"
        "merchant_review_changed", "merchant_review_added", "restaurant_review_added" -> "merchant_review_changed"
        "delivery_tracking_sample", "courier_location_sample", "delivery_location_sample" ->
            "delivery_tracking_sample"
        else -> null
    }

    private fun currency(value: BigDecimal): Double =
        value.setScale(2, RoundingMode.HALF_UP).toDouble()
}
