package com.dynamicworld.shopping.domain

import com.dynamicworld.shopping.database.ShoppingOrder
import org.junit.Assert.*
import org.junit.Test

class ShoppingCheckoutSummaryTest {
    @Test fun `checkout exposes actual brand quantity variant shipping address and total`() {
        val order = ShoppingOrder(
            order_id = "order_1", status = "pending_payment", total_minor = 3850,
            item_summary = "Bag ×2", delivery_address_snapshot = "Alex, 12 Main St, Beijing, 100000",
            delivery_option_snapshot = "Express", delivery_fee_minor = 250, created_at = 1, updated_at = 1,
        )
        val summary = shoppingCheckoutSummary(order, listOf(ShoppingCheckoutLine("Bag", "V4", "Large", 2, 1800)))
        assertTrue(summary.contains("V4 · Bag · Large ×2 · USD 18.00 each"))
        assertTrue(summary.contains("Delivery: Express · USD 2.50"))
        assertTrue(summary.contains("Deliver to: Alex, 12 Main St, Beijing, 100000"))
        assertTrue(summary.contains("Total: USD 38.50"))
    }

    @Test fun `multiple items cannot be silently dropped at the wire limit`() {
        val order = ShoppingOrder("order_1", "pending_payment", 1, item_summary = "items", created_at = 1, updated_at = 1)
        assertThrows(IllegalArgumentException::class.java) {
            shoppingCheckoutSummary(order, List(30) { ShoppingCheckoutLine("item".repeat(30), "brand", "", 1, 1) })
        }
    }
}
