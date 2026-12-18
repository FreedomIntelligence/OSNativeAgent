package com.dynamicworld.payment.domain

import com.dynamicworld.paymentprotocol.PaymentProtocol
import org.junit.Assert.*
import org.junit.Test

class PaymentWithdrawalProtocolTest {
    private val source = "com.dynamicworld.ticketbooking"
    private val request = PaymentProtocol.WithdrawRequest("withdraw-1", source, "order-1", "Trip cancelled")
    @Test fun `only attested allowlisted merchant may withdraw its orders`() {
        assertNull(PaymentProtocol.validateWithdrawal(request, PaymentProtocol.SenderIdentity(37, source)))
        assertEquals("sender_identity_mismatch", PaymentProtocol.validateWithdrawal(request, PaymentProtocol.SenderIdentity(37, "com.dynamicworld.shopping")))
        assertEquals("unknown_source", PaymentProtocol.validateWithdrawal(request.copy(sourceApp = "com.dynamicworld.sms"), PaymentProtocol.SenderIdentity(37, "com.dynamicworld.sms")))
        assertEquals("sender_identity_missing", PaymentProtocol.validateWithdrawal(request, PaymentProtocol.SenderIdentity(37, null)))
        assertEquals("sender_identity_unsupported", PaymentProtocol.validateWithdrawal(request, PaymentProtocol.SenderIdentity(33, source)))
    }
    @Test fun `withdrawal is amount free and rejects malformed correlation`() {
        val sender = PaymentProtocol.SenderIdentity(37, source)
        assertEquals("missing_order_handle", PaymentProtocol.validateWithdrawal(request.copy(orderHandle = " "), sender))
        assertEquals("missing_idempotency_key", PaymentProtocol.validateWithdrawal(request.copy(idempotencyKey = ""), sender))
        assertEquals("invalid_withdrawal_payload", PaymentProtocol.validateWithdrawal(request.copy(reason = "x\u0000y"), sender))
        assertEquals("invalid_withdrawal_payload", PaymentProtocol.validateWithdrawal(request.copy(reason = "x".repeat(501)), sender))
    }
    @Test fun `separate authenticated ACK never requires fabricated money`() {
        val result = PaymentProtocol.WithdrawResult("order-1", "withdraw-1", "receipt-1", "closed")
        val sender = PaymentProtocol.SenderIdentity(37, PaymentProtocol.PAYMENT_PACKAGE)
        assertNull(PaymentProtocol.validateWithdrawResult(result, sender))
        assertNull(PaymentProtocol.validateWithdrawResult(result.copy(outcome = "already_paid"), sender))
        assertEquals("sender_identity_mismatch", PaymentProtocol.validateWithdrawResult(result, PaymentProtocol.SenderIdentity(37, source)))
        assertEquals("missing_receipt_id", PaymentProtocol.validateWithdrawResult(result.copy(receiptId = ""), sender))
        assertEquals("invalid_withdrawal_outcome", PaymentProtocol.validateWithdrawResult(result.copy(outcome = "refunded"), sender))
    }
}
