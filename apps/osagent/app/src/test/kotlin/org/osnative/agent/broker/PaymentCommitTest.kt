package org.osnative.agent.broker

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PaymentCommitTest {
    @Test
    fun paymentCommitmentsNeedConfirmation() {
        assertTrue(commitsPayment("Confirm payment  com.dynamicworld.payment:id/btn_confirm_payment", "tap"))
        assertTrue(commitsPayment("  confirmPayment", "tap"))
        assertTrue(commitsPayment("确认支付", "tap"))
        assertTrue(commitsPayment("Pay $51.00", "tap"))
        assertTrue(commitsPayment(null, "tap"))
        assertTrue(commitsPayment("Card number", "type into"))
    }

    @Test
    fun browsingThePaymentAppDoesNot() {
        assertFalse(commitsPayment("›  ", "tap"))
        assertFalse(commitsPayment("Wallet  wallet_tab", "tap"))
        assertFalse(commitsPayment("Order 1815217183026  record_row", "tap"))
        assertFalse(commitsPayment("Back  nav_back", "tap"))
        assertFalse(commitsPayment("Display details  display_details", "tap"))
        assertFalse(commitsPayment("Activity  nav_payment_history", "tap"))
        assertFalse(commitsPayment("Requests (1)  nav_pending_payments", "tap"))
        assertFalse(commitsPayment("待付款（1）  nav_pending_payments", "tap"))
        assertFalse(commitsPayment("账单  nav_payment_history", "tap"))
        assertFalse(commitsPayment("Payment details  payment_receipt_row", "tap"))
        assertFalse(commitsPayment("›  nav_receipt_checkout_7f3a", "tap"))
    }

    @Test
    fun anActionInAViewStillNeedsConfirmation() {
        assertTrue(commitsPayment("Confirm payment  request_details_confirm", "tap"))
        assertTrue(commitsPayment("Pay $176.00  checkout_details", "tap"))
        assertTrue(commitsPayment("确认付款  payment_details", "tap"))
        assertTrue(commitsPayment("Pay  checkout_details", "tap"))
        assertTrue(commitsPayment("Pay $176.00  btn_confirm_payment", "tap"))
        assertTrue(commitsPayment("Retry  btn_retry_payment_checkout_7f3a", "tap"))
    }

    private fun c(label: String, clickable: Boolean = true, enabled: Boolean = true) = UiControl(label, clickable, enabled)

    @Test
    fun onlyAVisiblePayControlMeansAPaymentAwaitsTheUser() {
        assertTrue(checkoutVisibleIn(listOf(c("Amount due", clickable = false), c("Pay $375.00"))))
        assertTrue(checkoutVisibleIn(listOf(c("立即支付"))))
        assertFalse(checkoutVisibleIn(listOf(c("Wallet"), c("Activity"), c("Order 1815217183026"))))
        assertFalse(checkoutVisibleIn(listOf(c("Pay $375.00", clickable = false))))
        assertFalse(checkoutVisibleIn(listOf(c("Pay $375.00", enabled = false))))
    }

    @Test
    fun openingAnOrdinaryAppNeverCreatesAPaymentHandoff() {
        for (checkout in listOf(true, false, null)) assertNull(paymentHandoffKind(false, checkout))
    }

    @Test
    fun paymentAppLaunchRequiresObservedCheckoutBeforeWaiting() {
        assertEquals("payment_app_open", paymentHandoffKind(true, null))
        assertEquals("payment_app_open", paymentHandoffKind(true, false))
        assertEquals("payment_screen", paymentHandoffKind(true, true))
    }
}
