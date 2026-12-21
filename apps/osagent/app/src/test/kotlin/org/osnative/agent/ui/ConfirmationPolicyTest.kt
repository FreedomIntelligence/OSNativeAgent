package org.osnative.agent.ui

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfirmationPolicyTest {
    @After
    fun reset() = ConfirmationPolicy.apply(null)

    @Test
    fun everythingIsConfirmedUntilTheRuntimeSaysOtherwise() {
        ConfirmationPolicy.apply(null)
        assertTrue(ConfirmationPolicy.confirmsEverydayActions())
        ConfirmationPolicy.apply("all")
        assertTrue(ConfirmationPolicy.confirmsEverydayActions())
        ConfirmationPolicy.apply("unexpected")
        assertTrue(ConfirmationPolicy.confirmsEverydayActions())
    }

    @Test
    fun paymentsPolicyLeavesEverydayActionsToTheDelegation() {
        ConfirmationPolicy.apply("payments")
        assertFalse(ConfirmationPolicy.confirmsEverydayActions())
    }
}
