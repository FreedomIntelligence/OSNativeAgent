package com.dynamicworld.payment

import com.dynamicworld.payment.database.entities.PendingPayment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PaymentPresentationTest {
    private fun checkout(status: String, id: String = "checkout_one") = PendingPayment(
        checkout_id = id, idempotency_key = id, request_fingerprint = "fingerprint",
        source_app = "com.dynamicworld.fooddelivery", order_handle = "order_one",
        merchant = "Merchant", amount = 25.0, status = status, created_at = 1L,
    )

    @Test
    fun paidCheckoutShowsReceiptEvenBeforeHistoryFlowRefreshes() {
        val paid = checkout("paid")
        assertEquals(paid, settledCheckoutRecord(paid, emptyList())?.checkout)
    }

    @Test
    fun unpaidStatesNeverBecomeSuccessfulReceipts() {
        for (status in listOf("pending", "declined", "expired", "unknown")) {
            assertNull(settledCheckoutRecord(checkout(status), emptyList()))
        }
        assertNull(settledCheckoutRecord(null, emptyList()))
    }

    @Test
    fun historyJoinUsesExactCheckoutAndCurrentCommittedStatus() {
        val stale = PaymentHistoryEntry(checkout("pending"), null, null, null)
        val unrelated = PaymentHistoryEntry(checkout("paid", "other"), null, null, null)
        val result = settledCheckoutRecord(checkout("paid"), listOf(unrelated, stale))!!
        assertEquals("checkout_one", result.checkout.checkout_id)
        assertEquals("paid", result.checkout.status)
    }

    @Test
    fun successiveMerchantRequestsSelectTheirOwnOrderRatherThanTheFirstPendingItem() {
        val first = checkout("pending", "first")
        val second = checkout("pending", "second").copy(order_handle = "order_two")
        val rows = listOf(first, second)
        assertEquals("first", requestedCheckout("order_one", rows)?.checkout_id)
        assertEquals("second", requestedCheckout("order_two", rows)?.checkout_id)
        assertEquals("first", requestedCheckout("order_one", rows)?.checkout_id)
        assertNull(requestedCheckout("not_delivered_yet", rows))
        assertNull(requestedCheckout("", rows))
    }

    @Test
    fun reopeningAPaidOrderUsesItsReceiptAndNeverSelectsAnOlderPendingAttempt() {
        val old = checkout("pending", "old").copy(created_at = 1L, updated_at = 1L)
        val paid = checkout("paid", "new").copy(created_at = 2L, updated_at = 3L)
        val selected = requestedCheckout("order_one", listOf(old, paid))!!
        assertEquals("new", selected.checkout_id)
        assertEquals(paid, settledCheckoutRecord(selected, emptyList())?.checkout)
    }

    @Test
    fun matchingOrderSelectionPreservesClosedStateAndUsesDeterministicLatestRevision() {
        val first = checkout("declined", "first").copy(updated_at = 2L)
        val latest = checkout("expired", "second").copy(updated_at = 3L)
        assertEquals(latest, requestedCheckout(" order_one ", listOf(first, latest)))
        assertEquals(latest, requestedCheckout("order_one", listOf(latest, first)))
        assertNull(settledCheckoutRecord(latest, emptyList()))
    }
    @Test
    fun ambiguousLocalOrderHandleNeverAutoOpensAnotherMerchantCheckout() {
        val ticket = checkout("expired", "ticket").copy(source_app = "com.dynamicworld.ticketbooking")
        val shopping = checkout("pending", "shopping").copy(source_app = "com.dynamicworld.shopping", created_at = 99)
        assertNull(requestedCheckout("order_one", listOf(ticket, shopping)))
        assertNull(requestedCheckout("order_one", listOf(shopping, ticket)))
    }

}
