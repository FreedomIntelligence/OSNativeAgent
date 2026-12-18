package com.dynamicworld.fooddelivery.domain

import com.dynamicworld.fooddelivery.database.entities.Order
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class FoodCheckoutSummaryTest {
    @Test fun `confirmation includes committed menu items fees destination and estimate`() {
        val order = Order(
            restaurant_id = 1, status = "pending_payment", subtotal = 20.0, delivery_fee = 2.0, tax = 1.6,
            tip = 2.0, total = 25.6, delivery_address = "12 Main St", delivery_instructions = "Front desk",
            phone_number = "PRIVATE_PHONE", customer_dob = "PRIVATE_DOB",
            estimated_delivery_start_at = Instant.parse("2027-03-01T11:00:00Z").toEpochMilli(),
            estimated_delivery_end_at = Instant.parse("2027-03-01T11:30:00Z").toEpochMilli(),
        )
        val summary = foodCheckoutSummary(order, "Noodle House", listOf(FoodCheckoutLine("Noodles", 2, 10.0, "No peanuts")), ZoneId.of("Asia/Shanghai"))
        listOf("Noodle House", "Noodles ×2 · USD 10.00 each · No peanuts", "Subtotal: USD 20.00",
            "Delivery: USD 2.00 · Tax: USD 1.60 · Tip: USD 2.00", "Deliver to: 12 Main St",
            "Delivery instructions: Front desk", "2027-03-01T19:00:00+08:00", "2027-03-01T19:30:00+08:00", "Total: USD 25.60").forEach {
            assertTrue("Missing $it", summary.contains(it))
        }
        assertFalse(summary.contains("PRIVATE_PHONE"))
        assertFalse(summary.contains("PRIVATE_DOB"))
    }
}
