package com.dynamicworld.fooddelivery.domain

/** Pure order lifecycle policy shared by UI, payment, world sync, and alarms. */
object FoodOrderPolicy {
    const val PENDING_PAYMENT = "pending_payment"
    const val CONFIRMED = "confirmed"
    const val PREPARING = "preparing"
    const val OUT_FOR_DELIVERY = "out_for_delivery"
    const val DELIVERED = "delivered"
    const val CANCELLED = "cancelled"
    const val REFUNDED = "refunded"

    const val CONFIRMED_TO_PREPARING_MS = 2 * 60_000L
    const val PREPARING_TO_OUT_FOR_DELIVERY_MS = 4 * 60_000L
    const val OUT_FOR_DELIVERY_TO_DELIVERED_MS = 8 * 60_000L

    private val forward = mapOf(
        PENDING_PAYMENT to CONFIRMED,
        CONFIRMED to PREPARING,
        PREPARING to OUT_FOR_DELIVERY,
        OUT_FOR_DELIVERY to DELIVERED,
    )

    fun isKnown(status: String): Boolean = status in setOf(
        PENDING_PAYMENT, CONFIRMED, PREPARING, OUT_FOR_DELIVERY, DELIVERED, CANCELLED, REFUNDED)

    fun next(status: String): String? = forward[status]

    fun canTransition(from: String, to: String): Boolean =
        (forward[from] == to) ||
            (to == CANCELLED && canCancel(from)) ||
            (from == CANCELLED && to == REFUNDED)

    fun canCancel(status: String): Boolean = status in setOf(
        PENDING_PAYMENT, CONFIRMED, PREPARING)

    fun nextTransitionAt(status: String, enteredAt: Long, estimatedDeliveryAt: Long = 0L): Long? = when (status) {
        CONFIRMED -> maxOf(enteredAt + CONFIRMED_TO_PREPARING_MS, estimatedDeliveryAt - PREPARING_TO_OUT_FOR_DELIVERY_MS - OUT_FOR_DELIVERY_TO_DELIVERED_MS)
        PREPARING -> maxOf(enteredAt + PREPARING_TO_OUT_FOR_DELIVERY_MS, estimatedDeliveryAt - OUT_FOR_DELIVERY_TO_DELIVERED_MS)
        OUT_FOR_DELIVERY -> maxOf(enteredAt + OUT_FOR_DELIVERY_TO_DELIVERED_MS, estimatedDeliveryAt)
        else -> null
    }

    fun effectType(status: String): String = when (status) {
        PENDING_PAYMENT -> "order_awaiting_payment"
        CONFIRMED -> "order_confirmed"
        PREPARING -> "order_preparing"
        OUT_FOR_DELIVERY -> "order_out_for_delivery"
        DELIVERED -> "order_delivered"
        CANCELLED -> "order_cancelled"
        REFUNDED -> "order_refunded"
        else -> "order_changed"
    }

    fun publicSummary(status: String, restaurantName: String, reason: String = ""): String {
        val base = when (status) {
            PENDING_PAYMENT -> "Payment needed for your $restaurantName order"
            CONFIRMED -> "$restaurantName confirmed your order"
            PREPARING -> "$restaurantName is preparing your order"
            OUT_FOR_DELIVERY -> "Your $restaurantName order is out for delivery"
            DELIVERED -> "Your $restaurantName order was delivered"
            CANCELLED -> "Your $restaurantName order was cancelled"
            REFUNDED -> "Your $restaurantName order was refunded"
            else -> "Your $restaurantName order changed"
        }
        return reason.trim().takeIf { it.isNotEmpty() }?.let { "$base · $it" } ?: base
    }
}

/** Pure mapping between benchmark logical time and Android's wall-clock alarm transport. */
object FoodLogicalClockPolicy {
    private const val MIN_ALARM_DELAY_MS = 1_000L

    fun wallAlarmTrigger(
        logicalNow: Long,
        logicalDeadline: Long?,
        wallNow: Long,
        scenarioControlled: Boolean,
    ): Long? {
        if (scenarioControlled) return null
        if (logicalDeadline == null || logicalDeadline <= 0L) return null
        require(logicalNow > 0L) { "logical_now_must_be_positive" }
        require(wallNow > 0L) { "wall_now_must_be_positive" }
        val delay = (logicalDeadline - logicalNow).coerceAtLeast(MIN_ALARM_DELAY_MS)
        return wallNow + delay
    }
}
