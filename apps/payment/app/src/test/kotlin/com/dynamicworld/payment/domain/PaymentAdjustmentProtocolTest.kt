package com.dynamicworld.payment.domain

import com.dynamicworld.paymentprotocol.PaymentProtocol
import org.junit.Assert.*
import org.junit.Test

class PaymentAdjustmentProtocolTest {
    private val sender = PaymentProtocol.SenderIdentity(37, "com.dynamicworld.ticketbooking")
    private val request = PaymentProtocol.RefundRequest("r1", sender.packageName!!, "ticket1", 16.0, "Fare adjustment", "revision1")
    @Test fun ticketAdjustmentAllowsOnlyAvailableMoney() {
        assertNull(PaymentProtocol.validateRefund(request, sender, 176.0, "completed"))
        assertNull(PaymentProtocol.validateRefund(request, sender, 160.0, "partially_refunded"))
        assertEquals("refund_exceeds_payment", PaymentProtocol.validateRefund(request, sender, 15.0, "partially_refunded"))
    }
    @Test fun legacyPartialRequestsStillRejectAndUnrelatedMerchantsCannotOptIn() {
        assertEquals("partial_refund_unsupported", PaymentProtocol.validateRefund(request.copy(adjustmentId = ""), sender, 176.0, "completed"))
        val food = sender.copy(packageName = "com.dynamicworld.fooddelivery")
        assertEquals("invalid_adjustment_id", PaymentProtocol.validateRefund(request.copy(sourceApp = food.packageName!!), food, 176.0, "completed"))
        assertEquals("sender_identity_mismatch", PaymentProtocol.validateRefund(request, food, 176.0, "completed"))
    }
}
