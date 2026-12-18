package com.dynamicworld.fooddelivery.ui

import org.junit.Assert.*
import org.junit.Test

class CheckoutReadinessTest {
    @Test fun missingAddressOffersAnActionRatherThanAnUnexplainedDisabledButton() {
        assertEquals(CheckoutNextAction.CHOOSE_ADDRESS, checkoutNextAction(false, true, true, true, 7.49, 15.0))
    }
    @Test fun subtotalMustReachMinimumEvenWhenTotalWithFeesIsHigher() {
        assertEquals(7.51, minimumOrderShortfall(7.49, 15.0), 0.0001)
        assertEquals(CheckoutNextAction.ADD_ITEMS, checkoutNextAction(true, true, true, true, 14.99, 15.0))
        assertEquals(CheckoutNextAction.SUBMIT, checkoutNextAction(true, true, true, true, 15.0, 15.0))
    }
    @Test fun closedRestaurantAndOfflineStateRemainBlocked() {
        assertEquals(CheckoutNextAction.UNAVAILABLE, checkoutNextAction(true, true, true, false, 20.0, 15.0))
        assertEquals(CheckoutNextAction.OFFLINE, checkoutNextAction(true, true, false, true, 20.0, 15.0))
    }
    @Test fun addingSelectedQuantityIsAllOrNothing() {
        assertNull(cartQuantityAfterAdd(3, 3, 5, true))
        assertEquals(5, cartQuantityAfterAdd(3, 2, 5, true))
        assertNull(cartQuantityAfterAdd(0, 1, 5, false))
        assertNull(cartQuantityAfterAdd(0, 0, 5, true))
    }
}
