package com.dynamicworld.fooddelivery.ui

import java.math.BigDecimal

enum class CheckoutNextAction { CHOOSE_ADDRESS, ADD_ITEMS, OFFLINE, UNAVAILABLE, SUBMIT }

fun minimumOrderShortfall(subtotal: Double, minimum: Double): Double =
    BigDecimal.valueOf(minimum).subtract(BigDecimal.valueOf(subtotal)).max(BigDecimal.ZERO).toDouble()

fun checkoutNextAction(hasAddress: Boolean, hasItems: Boolean, networkAvailable: Boolean,
    deliveryAvailable: Boolean, subtotal: Double, minimum: Double): CheckoutNextAction = when {
    !networkAvailable -> CheckoutNextAction.OFFLINE
    !deliveryAvailable -> CheckoutNextAction.UNAVAILABLE
    !hasAddress -> CheckoutNextAction.CHOOSE_ADDRESS
    !hasItems || minimumOrderShortfall(subtotal, minimum) > 0 -> CheckoutNextAction.ADD_ITEMS
    else -> CheckoutNextAction.SUBMIT
}

fun cartQuantityAfterAdd(current: Int, requested: Int, stock: Int, available: Boolean): Int? =
    if (!available || requested !in 1..99 || current < 0 || stock < 0 || requested > stock - current) null
    else current + requested
