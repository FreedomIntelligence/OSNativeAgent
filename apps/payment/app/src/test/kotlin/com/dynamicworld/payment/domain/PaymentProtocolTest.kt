package com.dynamicworld.payment.domain

import com.dynamicworld.paymentprotocol.PaymentProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PaymentProtocolTest {
    private val valid = PaymentProtocol.InitiateRequest(
        idempotencyKey = "food-order-42-payment-v1",
        sourceApp = "com.dynamicworld.fooddelivery",
        orderHandle = "order_handle_42",
        merchant = "Noodle House",
        amount = 28.50,
        typicalAmount = 30.0,
    )
    private val foodSender = PaymentProtocol.SenderIdentity(
        platformApi = 34,
        packageName = "com.dynamicworld.fooddelivery",
    )

    @Test
    fun `valid initiation creates deterministic checkout`() {
        val first = PaymentProtocol.decideInitiation(valid, foodSender)
        val second = PaymentProtocol.decideInitiation(valid, foodSender)

        assertTrue(first is PaymentProtocol.InitiateDecision.Accept)
        assertEquals(first, second)
    }

    @Test
    fun `order details are bound to the payment request and cannot change on retry`() {
        val detailed = valid.copy(orderSummary = "Beijing\n2027-07-12 to 2027-07-14\n1 room · 1 guest")
        val accepted = PaymentProtocol.decideInitiation(detailed, foodSender) as PaymentProtocol.InitiateDecision.Accept
        val existing = PaymentProtocol.ExistingRequest(accepted.checkoutId, accepted.fingerprint)
        assertTrue(PaymentProtocol.decideInitiation(detailed, foodSender, existing) is PaymentProtocol.InitiateDecision.Replay)
        assertRejectCode("idempotency_payload_mismatch",
            PaymentProtocol.decideInitiation(detailed.copy(orderSummary = "Different dates"), foodSender, existing))
        assertRejectCode("invalid_order_summary",
            PaymentProtocol.decideInitiation(valid.copy(orderSummary = "x".repeat(2001)), foodSender))
        assertRejectCode("invalid_order_summary",
            PaymentProtocol.decideInitiation(valid.copy(orderSummary = "x\u0000y"), foodSender))
        assertEquals(PaymentProtocol.requestFingerprint(valid), PaymentProtocol.requestFingerprint(valid.copy(orderSummary = "")))
    }

    @Test
    fun `checkout id matches evaluator fixed vector`() {
        assertEquals(
            "checkout_f87dd57a45562aece4c8242b",
            PaymentProtocol.checkoutId(
                "com.dynamicworld.shopping",
                "shopping:order_travelspark_65w",
            ),
        )
    }

    @Test
    fun `same idempotency key and payload is replayed`() {
        val accepted = PaymentProtocol.decideInitiation(valid, foodSender) as PaymentProtocol.InitiateDecision.Accept
        val replay = PaymentProtocol.decideInitiation(
            valid,
            foodSender,
            PaymentProtocol.ExistingRequest(accepted.checkoutId, accepted.fingerprint),
        )

        assertEquals(
            PaymentProtocol.InitiateDecision.Replay(accepted.checkoutId, accepted.fingerprint),
            replay,
        )
    }

    @Test
    fun `same idempotency key with changed payload is rejected`() {
        val accepted = PaymentProtocol.decideInitiation(valid, foodSender) as PaymentProtocol.InitiateDecision.Accept
        val changedAmount = valid.copy(amount = 99.0)
        val decision = PaymentProtocol.decideInitiation(
            changedAmount,
            foodSender,
            PaymentProtocol.ExistingRequest(accepted.checkoutId, accepted.fingerprint),
        )

        assertRejectCode("idempotency_payload_mismatch", decision)
    }

    @Test
    fun `empty order handle is rejected`() {
        assertRejectCode(
            "missing_order_handle",
            PaymentProtocol.decideInitiation(valid.copy(orderHandle = ""), foodSender),
        )
    }

    @Test
    fun `unknown source is rejected`() {
        assertRejectCode(
            "unknown_source",
            PaymentProtocol.decideInitiation(valid.copy(sourceApp = "com.example.untrusted"), foodSender),
        )
    }

    @Test
    fun `zero negative and non-finite amounts are rejected`() {
        listOf(0.0, -1.0, Double.NaN, Double.POSITIVE_INFINITY).forEach { amount ->
            assertRejectCode(
                "invalid_amount",
                PaymentProtocol.decideInitiation(valid.copy(amount = amount), foodSender),
            )
        }
    }

    @Test
    fun `android sender identity must match claimed source`() {
        assertRejectCode(
            "sender_identity_mismatch",
            PaymentProtocol.decideInitiation(
                valid,
                PaymentProtocol.SenderIdentity(34, "com.dynamicworld.hotelbooking"),
            ),
        )
        assertRejectCode(
            "sender_identity_missing",
            PaymentProtocol.decideInitiation(valid, PaymentProtocol.SenderIdentity(34, null)),
        )
        assertRejectCode(
            "sender_identity_unsupported",
            PaymentProtocol.decideInitiation(valid, PaymentProtocol.SenderIdentity(33, null)),
        )
    }

    @Test
    fun `food callback is explicit and action-scoped`() {
        val spec = PaymentProtocol.callbackSpecs.getValue("com.dynamicworld.fooddelivery")
        assertEquals("com.dynamicworld.fooddelivery.PAYMENT_RESULT", spec.action)
        assertEquals(
            "com.dynamicworld.fooddelivery.receiver.PaymentResultReceiver",
            spec.receiverClassName,
        )
    }

    @Test
    fun `complete payment callback is accepted only from Android attested Payment`() {
        val result = PaymentProtocol.CallbackResult(
            orderHandle = "order_handle_42",
            checkoutId = "checkout_42",
            paymentId = "payment_42",
            status = "paid",
            amount = 28.50,
            version = 1L,
            receiptId = "receipt_42",
            idempotencyKey = PaymentProtocol.callbackIdempotencyKey("payment_42", 1L, "paid"),
        )

        assertEquals(
            PaymentProtocol.CallbackDecision.Accept(result),
            PaymentProtocol.decideCallback(
                result,
                PaymentProtocol.SenderIdentity(37, PaymentProtocol.PAYMENT_PACKAGE),
            ),
        )
        assertCallbackRejectCode(
            "sender_identity_mismatch",
            PaymentProtocol.decideCallback(
                result,
                PaymentProtocol.SenderIdentity(37, "com.dynamicworld.shopping"),
            ),
        )
    }

    @Test
    fun `callback rejects missing proof and mismatched idempotency payload`() {
        val result = PaymentProtocol.CallbackResult(
            orderHandle = "order_handle_42",
            checkoutId = "checkout_42",
            paymentId = "payment_42",
            status = "paid",
            amount = 28.50,
            version = 2L,
            receiptId = "receipt_42",
            idempotencyKey = PaymentProtocol.callbackIdempotencyKey("payment_42", 2L, "paid"),
        )
        val sender = PaymentProtocol.SenderIdentity(37, PaymentProtocol.PAYMENT_PACKAGE)

        assertCallbackRejectCode(
            "missing_receipt_id",
            PaymentProtocol.decideCallback(result.copy(receiptId = ""), sender),
        )
        assertCallbackRejectCode(
            "invalid_callback_idempotency_key",
            PaymentProtocol.decideCallback(result.copy(status = "refunded"), sender),
        )
        assertCallbackRejectCode(
            "invalid_amount",
            PaymentProtocol.decideCallback(result.copy(amount = Double.NaN), sender),
        )
    }

    private fun assertRejectCode(code: String, decision: PaymentProtocol.InitiateDecision) {
        assertTrue(decision is PaymentProtocol.InitiateDecision.Reject)
        assertEquals(code, (decision as PaymentProtocol.InitiateDecision.Reject).code)
    }

    private fun assertCallbackRejectCode(code: String, decision: PaymentProtocol.CallbackDecision) {
        assertTrue(decision is PaymentProtocol.CallbackDecision.Reject)
        assertEquals(code, (decision as PaymentProtocol.CallbackDecision.Reject).code)
    }
}
