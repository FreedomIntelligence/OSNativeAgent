package com.dynamicworld.shopping.domain

import org.junit.Assert.*
import org.junit.Test

class ShoppingWorldPolicyTest {
    @Test fun deliveryAdvancesButDoesNotResurrectOrForgePayment() {
        assertTrue(allowedShoppingWorldTransition("paid", "preparing", "shipped", "in_transit"))
        assertTrue(allowedShoppingWorldTransition("shipped", "delayed", "delivered", "delivered"))
        assertFalse(allowedShoppingWorldTransition("shipped", "delayed", "paid", "preparing"))
        assertFalse(allowedShoppingWorldTransition("shipped", "delayed", "shipped", "in_transit", 3))
        assertFalse(allowedShoppingWorldTransition("delivered", "delivered", "paid", "preparing"))
        assertFalse(allowedShoppingWorldTransition("pending_payment", "payment_pending", "paid", "preparing"))
        assertFalse(allowedShoppingWorldTransition("cancelled", "cancelled", "shipped", "in_transit"))
    }
}
