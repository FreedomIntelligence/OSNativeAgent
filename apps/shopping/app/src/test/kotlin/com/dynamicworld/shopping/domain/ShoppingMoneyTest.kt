package com.dynamicworld.shopping.domain

import org.junit.Assert.*
import org.junit.Test

class ShoppingMoneyTest {
    @Test fun displayPreservesCurrencyAndExactMinorAmount() {
        assertEquals("CNY 129.00", shoppingMoney(12900, "CNY"))
        assertEquals("$0.01", shoppingMoney(1))
        assertEquals("$92233720368547758.07", shoppingMoney(Long.MAX_VALUE))
    }
    @Test fun unsupportedAndMixedCurrenciesCannotBecomeUsdCharges() {
        assertNull(shoppingCurrencyConflict(listOf("USD", "USD")))
        assertNotNull(shoppingCurrencyConflict(listOf("CNY")))
        assertNotNull(shoppingCurrencyConflict(listOf("USD", "CNY")))
    }
}
