package com.dynamicworld.fooddelivery.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FoodCommercePolicyTest {
    @Test
    fun `payment result maps to a lifecycle transition`() {
        assertEquals("confirmed", FoodCommercePolicy.paymentTarget("PAID"))
        assertEquals("pending_payment", FoodCommercePolicy.paymentTarget("declined"))
        assertEquals("cancelled", FoodCommercePolicy.paymentTarget("failed"))
        assertEquals("cancelled", FoodCommercePolicy.paymentTarget("expired"))
        assertNull(FoodCommercePolicy.paymentTarget("processing"))
    }

    @Test
    fun `world prices and stocks reject impossible facts`() {
        assertTrue(FoodCommercePolicy.validPrice(0.0))
        assertFalse(FoodCommercePolicy.validPrice(-0.01))
        assertFalse(FoodCommercePolicy.validPrice(Double.NaN))
        assertTrue(FoodCommercePolicy.validStock(0))
        assertFalse(FoodCommercePolicy.validStock(-1))
    }

    @Test
    fun `world event aliases collapse to a typed contract`() {
        assertEquals("menu_price_changed", FoodCommercePolicy.normalizedWorldType("price_change"))
        assertEquals("menu_stock_changed", FoodCommercePolicy.normalizedWorldType("stock_changed"))
        assertEquals("order_status_changed", FoodCommercePolicy.normalizedWorldType("order_status"))
        assertEquals("delivery_tracking_sample", FoodCommercePolicy.normalizedWorldType("delivery_tracking_sample"))
        assertEquals("delivery_tracking_sample", FoodCommercePolicy.normalizedWorldType("courier_location_sample"))
        assertNull(FoodCommercePolicy.normalizedWorldType("oracle_answer"))
    }

    @Test
    fun `checkout money is rounded once and matches the payment amount`() {
        val subtotal = FoodCommercePolicy.subtotal(listOf(12.99 to 1))
        val tax = FoodCommercePolicy.tax(subtotal)
        val tip = FoodCommercePolicy.tip(subtotal, 15)
        val total = FoodCommercePolicy.total(subtotal, 2.99, tip)

        assertEquals(12.99, subtotal, 0.0)
        assertEquals(1.04, tax, 0.0)
        assertEquals(1.95, tip, 0.0)
        assertEquals(18.97, total, 0.0)
    }

    @Test
    fun `payment callback requires the Android attested Payment package`() {
        assertTrue(FoodCommercePolicy.trustedPaymentSender(34, "com.dynamicworld.payment"))
        assertFalse(FoodCommercePolicy.trustedPaymentSender(34, "com.dynamicworld.hotelbooking"))
        assertFalse(FoodCommercePolicy.trustedPaymentSender(34, null))
        assertFalse(FoodCommercePolicy.trustedPaymentSender(33, "com.dynamicworld.payment"))
    }
}
