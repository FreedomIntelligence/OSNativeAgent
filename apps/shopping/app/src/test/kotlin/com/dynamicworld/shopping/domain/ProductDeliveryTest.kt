package com.dynamicworld.shopping.domain

import com.dynamicworld.shopping.database.DeliveryOption
import org.junit.Assert.*
import org.junit.Test

class ProductDeliveryTest {
    private val standard = DeliveryOption("standard", "Standard", "Two-day delivery", 500, 2, is_selected = true)

    @Test fun selectedFeeIsShownOncePerOrder() {
        assertEquals("Standard · Delivery $5.00 per order", productDeliveryFee(listOf(standard), "USD"))
        assertEquals("Standard · Delivery $7.25 per order", productDeliveryFee(listOf(standard.copy(fee_minor = 725)), "USD"))
    }
    @Test fun freeAndMissingAreDifferent() {
        assertEquals("Standard · Free delivery", productDeliveryFee(listOf(standard.copy(fee_minor = 0)), "USD"))
        for (options in listOf(emptyList(), listOf(standard.copy(is_selected = false)), listOf(standard.copy(available = false)))) {
            assertEquals("Choose a delivery option at checkout to see the fee", productDeliveryFee(options, "USD"))
        }
    }
    @Test fun optionChangesUseCurrentSelection() {
        val express = standard.copy(option_id = "express", label = "Express", fee_minor = 899)
        assertEquals("Express · Delivery $8.99 per order", productDeliveryFee(listOf(standard.copy(is_selected = false), express), "USD"))
    }
}
