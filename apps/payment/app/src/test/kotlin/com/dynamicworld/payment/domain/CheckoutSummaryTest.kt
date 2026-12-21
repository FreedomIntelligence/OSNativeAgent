package com.dynamicworld.payment.domain

import com.dynamicworld.paymentprotocol.CheckoutSummary
import com.dynamicworld.paymentprotocol.PaymentProtocol
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.util.Locale

class CheckoutSummaryTest {
    @Test fun `money and phone timestamps remain unambiguous across locales`() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            assertEquals("USD 176.00", CheckoutSummary.usd(176.0))
            assertEquals("USD 36.01", CheckoutSummary.usdMinor(3601))
            assertEquals("2027-03-01T19:00:00+08:00", CheckoutSummary.time(
                Instant.parse("2027-03-01T11:00:00Z").toEpochMilli(), ZoneId.of("Asia/Shanghai")))
        } finally { Locale.setDefault(previous) }
    }

    @Test fun `long or corrupt order details are rejected without hiding conditions`() {
        assertEquals(2000, CheckoutSummary.lines("x".repeat(2000)).length)
        assertThrows(IllegalArgumentException::class.java) { CheckoutSummary.lines("x".repeat(2001)) }
        assertThrows(IllegalArgumentException::class.java) { CheckoutSummary.lines("safe", "bad\u0000value") }
        assertEquals("item\ntotal", CheckoutSummary.lines("item", "", "total"))
    }

    @Test fun `a frozen public summary passes the wire and is identity bound on replay`() {
        val summary = CheckoutSummary.lines("Storage bag ×2", "Deliver to: Home", "Total: USD 36.00")
        val request = PaymentProtocol.InitiateRequest(
            "shopping:order_1", "com.dynamicworld.shopping", "order_1", "Shopping Market", 36.0,
            orderSummary = summary,
        )
        val sender = PaymentProtocol.SenderIdentity(34, "com.dynamicworld.shopping")
        val accepted = PaymentProtocol.decideInitiation(request, sender) as PaymentProtocol.InitiateDecision.Accept
        val existing = PaymentProtocol.ExistingRequest(accepted.checkoutId, accepted.fingerprint)
        assertTrue(PaymentProtocol.decideInitiation(request, sender, existing) is PaymentProtocol.InitiateDecision.Replay)
        val changed = PaymentProtocol.decideInitiation(request.copy(orderSummary = summary.replace("×2", "×1")), sender, existing)
        assertEquals("idempotency_payload_mismatch", (changed as PaymentProtocol.InitiateDecision.Reject).code)
    }
}
