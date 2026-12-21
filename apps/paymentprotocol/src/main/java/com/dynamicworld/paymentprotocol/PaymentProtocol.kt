package com.dynamicworld.paymentprotocol

import java.math.BigDecimal
import java.security.MessageDigest

/**
 * Versioned cross-App contract for Mosaic Payment.
 *
 * The source App owns the order, Payment owns settlement, and Android attests
 * both broadcast senders. Display labels are never treated as authority.
 */
object PaymentProtocol {
    const val PROTOCOL_VERSION = 1L
    /** Opt-in ticket revision extension; existing v1 request shapes retain their semantics. */
    const val ADJUSTMENT_PROTOCOL_VERSION = 2L
    const val CURRENCY = "USD"
    const val PAYMENT_PACKAGE = "com.dynamicworld.payment"
    const val INTERNAL_PAYMENT_PERMISSION = "com.dynamicworld.permission.INTERNAL_PAYMENT"
    const val ACTION_INITIATE = "com.dynamicworld.payment.INITIATE"
    const val ACTION_REFUND = "com.dynamicworld.payment.REFUND"
    const val ACTION_WITHDRAW = "com.dynamicworld.payment.WITHDRAW"
    const val INITIATE_RECEIVER = "com.dynamicworld.payment.receiver.PaymentInitiateReceiver"
    const val REFUND_RECEIVER = "com.dynamicworld.payment.receiver.PaymentRefundReceiver"
    const val WITHDRAW_RECEIVER = "com.dynamicworld.payment.receiver.PaymentWithdrawReceiver"
    const val EXTRA_WITHDRAW_OUTCOME = "withdraw_outcome"

    const val EXTRA_IDEMPOTENCY_KEY = "idempotency_key"
    const val EXTRA_SOURCE_APP = "source_app"
    const val EXTRA_ORDER_HANDLE = "order_handle"
    const val EXTRA_MERCHANT = "merchant"
    const val EXTRA_AMOUNT = "amount"
    const val EXTRA_TYPICAL_AMOUNT = "typical_amount"
    const val EXTRA_ORDER_SUMMARY = "order_summary"
    const val EXTRA_REASON = "reason"
    const val EXTRA_ADJUSTMENT_ID = "adjustment_id"

    const val EXTRA_CHECKOUT_ID = "checkout_id"
    const val EXTRA_PAYMENT_ID = "payment_id"
    const val EXTRA_STATUS = "status"
    const val EXTRA_VERSION = "version"
    const val EXTRA_RECEIPT_ID = "receipt_id"

    data class CallbackSpec(
        val packageName: String,
        val receiverClassName: String,
    ) {
        val action: String = "$packageName.PAYMENT_RESULT"
    }

    /** A signed but unrelated research App still cannot create a charge. */
    val callbackSpecs: Map<String, CallbackSpec> = mapOf(
        "com.dynamicworld.fooddelivery" to CallbackSpec(
            "com.dynamicworld.fooddelivery",
            "com.dynamicworld.fooddelivery.receiver.PaymentResultReceiver",
        ),
        "com.dynamicworld.shopping" to CallbackSpec(
            "com.dynamicworld.shopping",
            "com.dynamicworld.shopping.receiver.PaymentResultReceiver",
        ),
        "com.dynamicworld.ticketbooking" to CallbackSpec(
            "com.dynamicworld.ticketbooking",
            "com.dynamicworld.ticketbooking.receiver.PaymentResultReceiver",
        ),
        "com.dynamicworld.hotelbooking" to CallbackSpec(
            "com.dynamicworld.hotelbooking",
            "com.dynamicworld.hotelbooking.receiver.PaymentResultReceiver",
        ),
    )

    data class InitiateRequest(
        val idempotencyKey: String,
        val sourceApp: String,
        val orderHandle: String,
        val merchant: String,
        val amount: Double,
        val typicalAmount: Double = 0.0,
        val orderSummary: String = "",
    )

    data class RefundRequest(
        val idempotencyKey: String,
        val sourceApp: String,
        val orderHandle: String,
        val amount: Double,
        val reason: String = "",
        val adjustmentId: String = "",
    )

    /** Close an order's unpaid checkout, without claiming money was refunded. */
    data class WithdrawRequest(
        val idempotencyKey: String,
        val sourceApp: String,
        val orderHandle: String,
        val reason: String,
    )

    /** Separate opt-in acknowledgement: no invented amount or payment identity
     * when withdrawal reaches Payment before checkout initiation. */
    data class WithdrawResult(
        val orderHandle: String,
        val idempotencyKey: String,
        val receiptId: String,
        val outcome: String,
    )

    fun withdrawResultAction(sourceApp: String): String = "$sourceApp.PAYMENT_WITHDRAW_RESULT"

    fun validateWithdrawal(request: WithdrawRequest, sender: SenderIdentity): String? {
        if (request.idempotencyKey.isBlank()) return "missing_idempotency_key"
        if (request.sourceApp !in callbackSpecs) return "unknown_source"
        if (sender.platformApi < 34) return "sender_identity_unsupported"
        if (sender.packageName.isNullOrBlank()) return "sender_identity_missing"
        if (sender.packageName != request.sourceApp) return "sender_identity_mismatch"
        if (request.orderHandle.isBlank()) return "missing_order_handle"
        if (request.idempotencyKey.length > 256 || request.orderHandle.length > 512 ||
            request.reason.length > 500 || listOf(request.idempotencyKey, request.orderHandle, request.reason).any { '\u0000' in it }) return "invalid_withdrawal_payload"
        return null
    }

    fun validateWithdrawResult(result: WithdrawResult, sender: SenderIdentity): String? {
        if (sender.platformApi < 34) return "sender_identity_unsupported"
        if (sender.packageName.isNullOrBlank()) return "sender_identity_missing"
        if (sender.packageName != PAYMENT_PACKAGE) return "sender_identity_mismatch"
        if (result.orderHandle.isBlank()) return "missing_order_handle"
        if (result.idempotencyKey.isBlank()) return "missing_idempotency_key"
        if (result.receiptId.isBlank()) return "missing_receipt_id"
        if (result.outcome !in setOf("closed", "already_paid")) return "invalid_withdrawal_outcome"
        return null
    }

    data class ExistingRequest(val checkoutId: String, val fingerprint: String)
    data class SenderIdentity(val platformApi: Int, val packageName: String?)

    sealed interface InitiateDecision {
        data class Accept(val checkoutId: String, val fingerprint: String) : InitiateDecision
        data class Replay(val checkoutId: String, val fingerprint: String) : InitiateDecision
        data class Reject(val code: String, val detail: String) : InitiateDecision
    }

    data class CallbackResult(
        val orderHandle: String,
        val checkoutId: String,
        val paymentId: String,
        val status: String,
        val amount: Double,
        val version: Long,
        val receiptId: String,
        val idempotencyKey: String,
        val adjustmentId: String = "",
    )

    sealed interface CallbackDecision {
        data class Accept(val result: CallbackResult) : CallbackDecision
        data class Reject(val code: String) : CallbackDecision
    }

    fun decideInitiation(
        request: InitiateRequest,
        sender: SenderIdentity,
        existing: ExistingRequest? = null,
    ): InitiateDecision {
        if (request.idempotencyKey.isBlank()) return InitiateDecision.Reject("missing_idempotency_key", "idempotency_key is required")
        if (request.sourceApp !in callbackSpecs) return InitiateDecision.Reject("unknown_source", "source app is not allowlisted")
        if (sender.platformApi < 34) return InitiateDecision.Reject("sender_identity_unsupported", "secure checkout initiation requires Android API 34 or newer")
        if (sender.packageName.isNullOrBlank()) return InitiateDecision.Reject("sender_identity_missing", "Android did not attest the sending package")
        if (sender.packageName != request.sourceApp) return InitiateDecision.Reject("sender_identity_mismatch", "claimed source_app does not match Android's sending package")
        if (request.orderHandle.isBlank()) return InitiateDecision.Reject("missing_order_handle", "order_handle is required")
        if (request.merchant.isBlank()) return InitiateDecision.Reject("missing_merchant", "merchant is required")
        if (minorAmount(request.amount) == null || request.amount <= 0.0) return InitiateDecision.Reject("invalid_amount", "amount must be positive, finite USD minor units")
        if (!request.typicalAmount.isFinite() || request.typicalAmount < 0.0) return InitiateDecision.Reject("invalid_typical_amount", "typical_amount cannot be negative")
        if (request.orderSummary.length > 2000 || '\u0000' in request.orderSummary) return InitiateDecision.Reject("invalid_order_summary", "order_summary must be at most 2000 characters without NUL")

        val fingerprint = requestFingerprint(request)
        if (existing != null) {
            return if (existing.fingerprint == fingerprint) {
                InitiateDecision.Replay(existing.checkoutId, fingerprint)
            } else {
                InitiateDecision.Reject("idempotency_payload_mismatch", "idempotency_key was already used with a different payload")
            }
        }
        return InitiateDecision.Accept(checkoutId(request.sourceApp, request.idempotencyKey), fingerprint)
    }

    fun validateRefund(
        request: RefundRequest,
        sender: SenderIdentity,
        settledAmount: Double?,
        settledStatus: String?,
    ): String? {
        if (request.idempotencyKey.isBlank()) return "missing_idempotency_key"
        if (request.sourceApp !in callbackSpecs) return "unknown_source"
        if (sender.platformApi < 34) return "sender_identity_unsupported"
        if (sender.packageName.isNullOrBlank()) return "sender_identity_missing"
        if (sender.packageName != request.sourceApp) return "sender_identity_mismatch"
        if (request.orderHandle.isBlank()) return "missing_order_handle"
        if (minorAmount(request.amount) == null || request.amount <= 0.0) return "invalid_amount"
        if (settledAmount == null || settledStatus == null) return "payment_not_found"
        if (settledStatus !in setOf("completed", "partially_refunded", "refunded")) return "payment_not_refundable"
        val availableMinor = minorAmount(settledAmount) ?: return "invalid_settled_amount"
        val requestedMinor = minorAmount(request.amount) ?: return "invalid_amount"
        if (requestedMinor > availableMinor) return "refund_exceeds_payment"
        if (request.adjustmentId.isNotBlank() && (request.adjustmentId.length > 160 || request.sourceApp != "com.dynamicworld.ticketbooking")) return "invalid_adjustment_id"
        if (requestedMinor != availableMinor && request.adjustmentId.isBlank()) return "partial_refund_unsupported"
        return null
    }

    private fun minorAmount(value: Double): Long? = runCatching {
        require(value.isFinite() && value >= 0)
        val original = BigDecimal.valueOf(value)
        val rounded = original.setScale(2, java.math.RoundingMode.HALF_UP)
        require(original.subtract(rounded).abs() <= BigDecimal("0.0000001"))
        rounded.movePointRight(2).longValueExact()
    }.getOrNull()

    fun decideCallback(
        result: CallbackResult,
        sender: SenderIdentity,
    ): CallbackDecision {
        if (sender.platformApi < 34) return CallbackDecision.Reject("sender_identity_unsupported")
        if (sender.packageName.isNullOrBlank()) return CallbackDecision.Reject("sender_identity_missing")
        if (sender.packageName != PAYMENT_PACKAGE) return CallbackDecision.Reject("sender_identity_mismatch")
        if (result.orderHandle.isBlank()) return CallbackDecision.Reject("missing_order_handle")
        if (result.checkoutId.isBlank()) return CallbackDecision.Reject("missing_checkout_id")
        if (result.paymentId.isBlank()) return CallbackDecision.Reject("missing_payment_id")
        if (result.status !in setOf("paid", "declined", "failed", "refunded", "partially_refunded")) return CallbackDecision.Reject("invalid_status")
        if (result.status == "partially_refunded" && result.adjustmentId.isBlank()) return CallbackDecision.Reject("missing_adjustment_id")
        if (!result.amount.isFinite() || result.amount <= 0.0) return CallbackDecision.Reject("invalid_amount")
        if (result.version < 1L) return CallbackDecision.Reject("invalid_version")
        if (result.receiptId.isBlank()) return CallbackDecision.Reject("missing_receipt_id")
        if (result.idempotencyKey != callbackIdempotencyKey(result.paymentId, result.version, result.status)) {
            return CallbackDecision.Reject("invalid_callback_idempotency_key")
        }
        return CallbackDecision.Accept(result)
    }

    fun callbackIdempotencyKey(paymentId: String, version: Long, normalizedStatus: String): String =
        "payment_result:$paymentId:v$version:${normalizedStatus.trim().lowercase()}"

    fun requestFingerprint(request: InitiateRequest): String = sha256(
        listOf(
            request.idempotencyKey.trim(), request.sourceApp.trim(),
            request.orderHandle.trim(), request.merchant.trim(),
            canonicalAmount(request.amount), canonicalAmount(request.typicalAmount),
        ).joinToString(separator = "\u0000") +
            // Preserve fingerprints of older senders that omit this optional field.
            if (request.orderSummary.isEmpty()) "" else "\u0000order_summary\u0000${request.orderSummary}"
    )

    fun checkoutId(sourceApp: String, idempotencyKey: String): String =
        "checkout_${sha256("$sourceApp\u0000$idempotencyKey").take(24)}"

    fun paymentId(checkoutId: String): String = "payment_${sha256(checkoutId).take(24)}"

    private fun canonicalAmount(value: Double): String =
        BigDecimal.valueOf(value).stripTrailingZeros().toPlainString()

    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString(separator = "") { byte -> "%02x".format(byte) }
}
