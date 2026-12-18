package com.dynamicworld.shopping.domain

import org.junit.Assert.*
import org.junit.Test

class CartMutationPolicyTest {
    @Test fun validNoOpIsAccepted() {
        val result = cartQuantityDecision(2, 2, 4, true, false)
        assertTrue(result.accepted)
        assertFalse(result.changed)
    }
    @Test fun removingAbsentLineIsAnAcceptedNoOp() {
        assertEquals(CartMutationResult(true, false, 0), cartQuantityDecision(null, 0, 0, false, false))
    }
    @Test fun unavailableItemsMayBeRemoved() {
        assertEquals(CartMutationResult(true, true, 0), cartQuantityDecision(2, 0, 0, false, false))
    }
    @Test fun additionsNeverWrapOrExceedStock() {
        assertFalse(cartQuantityDecision(Int.MAX_VALUE, 1, Int.MAX_VALUE, true, true).accepted)
        assertFalse(cartQuantityDecision(2, 3, 4, true, true).accepted)
    }
    @Test fun integerTransportRejectsBeforeNarrowing() {
        for (value in listOf(4294967297L, Long.MAX_VALUE, Long.MIN_VALUE, -1L, 100L)) {
            assertThrows(IllegalArgumentException::class.java) { checkedShoppingInteger(value, 0, 99) }
        }
        assertEquals(99, checkedShoppingInteger(99, 0, 99))
    }
}
