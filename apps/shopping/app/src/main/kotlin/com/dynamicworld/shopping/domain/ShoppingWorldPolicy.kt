package com.dynamicworld.shopping.domain

/** World delivery events cannot forge payment or reverse terminal fulfillment. */
internal fun allowedShoppingWorldTransition(status: String, tracking: String, nextStatus: String, nextTracking: String, minimumStage: Int = shoppingFulfillmentStage(status, tracking)): Boolean {
    if (status in setOf("pending_payment", "payment_failed", "cancelled", "refunded")) {
        return nextStatus == status && nextTracking == tracking
    }
    val stages = mapOf("preparing" to 0, "processing" to 0, "packed" to 1, "shipped" to 2, "in_transit" to 2, "out_for_delivery" to 3, "delivered" to 4)
    if (nextStatus !in setOf(status, "paid", "shipped", "delivered")) return false
    if (status == "delivered" && nextStatus != "delivered") return false
    if (status == "shipped" && nextStatus == "paid") return false
    if (tracking == "refund_pending") return nextTracking == tracking && nextStatus == status
    if (nextTracking == "delayed") return tracking != "delivered"
    if (tracking == "delayed") return (stages[nextTracking] ?: -1) >= minimumStage
    val oldStage = stages[tracking] ?: return nextTracking == tracking
    val nextStage = stages[nextTracking] ?: return false
    return nextStage >= maxOf(oldStage, minimumStage)
}

internal fun shoppingFulfillmentStage(status: String, tracking: String): Int = when (tracking) {
    "packed" -> 1
    "shipped", "in_transit" -> 2
    "out_for_delivery" -> 3
    "delivered" -> 4
    else -> when (status) { "shipped" -> 2; "delivered" -> 4; else -> 0 }
}
