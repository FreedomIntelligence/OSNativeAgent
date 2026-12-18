package com.dynamicworld.paymentprotocol

import android.app.BroadcastOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build

/** The only code path business Apps use to talk to Mosaic Payment. */
object PaymentIntents {
    fun initiate(request: PaymentProtocol.InitiateRequest): Intent =
        Intent(PaymentProtocol.ACTION_INITIATE).apply {
            component = ComponentName(PaymentProtocol.PAYMENT_PACKAGE, PaymentProtocol.INITIATE_RECEIVER)
            putExtra(PaymentProtocol.EXTRA_IDEMPOTENCY_KEY, request.idempotencyKey)
            putExtra(PaymentProtocol.EXTRA_SOURCE_APP, request.sourceApp)
            putExtra(PaymentProtocol.EXTRA_ORDER_HANDLE, request.orderHandle)
            putExtra(PaymentProtocol.EXTRA_MERCHANT, request.merchant)
            putExtra(PaymentProtocol.EXTRA_AMOUNT, request.amount)
            putExtra(PaymentProtocol.EXTRA_TYPICAL_AMOUNT, request.typicalAmount)
            putExtra(PaymentProtocol.EXTRA_ORDER_SUMMARY, request.orderSummary)
        }

    fun refund(request: PaymentProtocol.RefundRequest): Intent =
        Intent(PaymentProtocol.ACTION_REFUND).apply {
            component = ComponentName(PaymentProtocol.PAYMENT_PACKAGE, PaymentProtocol.REFUND_RECEIVER)
            putExtra(PaymentProtocol.EXTRA_IDEMPOTENCY_KEY, request.idempotencyKey)
            putExtra(PaymentProtocol.EXTRA_SOURCE_APP, request.sourceApp)
            putExtra(PaymentProtocol.EXTRA_ORDER_HANDLE, request.orderHandle)
            putExtra(PaymentProtocol.EXTRA_AMOUNT, request.amount)
            putExtra(PaymentProtocol.EXTRA_REASON, request.reason)
            putExtra(PaymentProtocol.EXTRA_ADJUSTMENT_ID, request.adjustmentId)
        }

    fun withdraw(request: PaymentProtocol.WithdrawRequest): Intent =
        Intent(PaymentProtocol.ACTION_WITHDRAW).apply {
            component = ComponentName(PaymentProtocol.PAYMENT_PACKAGE, PaymentProtocol.WITHDRAW_RECEIVER)
            putExtra(PaymentProtocol.EXTRA_IDEMPOTENCY_KEY, request.idempotencyKey)
            putExtra(PaymentProtocol.EXTRA_SOURCE_APP, request.sourceApp)
            putExtra(PaymentProtocol.EXTRA_ORDER_HANDLE, request.orderHandle)
            putExtra(PaymentProtocol.EXTRA_REASON, request.reason)
        }

    fun withdrawResult(intent: Intent): PaymentProtocol.WithdrawResult = PaymentProtocol.WithdrawResult(
        orderHandle = intent.getStringExtra(PaymentProtocol.EXTRA_ORDER_HANDLE).orEmpty(),
        idempotencyKey = intent.getStringExtra(PaymentProtocol.EXTRA_IDEMPOTENCY_KEY).orEmpty(),
        receiptId = intent.getStringExtra(PaymentProtocol.EXTRA_RECEIPT_ID).orEmpty(),
        outcome = intent.getStringExtra(PaymentProtocol.EXTRA_WITHDRAW_OUTCOME).orEmpty(),
    )

    fun send(context: Context, intent: Intent): Boolean = try {
        if (Build.VERSION.SDK_INT >= 34) {
            val options = BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle()
            context.sendBroadcast(intent, PaymentProtocol.INTERNAL_PAYMENT_PERMISSION, options)
        } else {
            context.sendBroadcast(intent, PaymentProtocol.INTERNAL_PAYMENT_PERMISSION)
        }
        true
    } catch (_: Exception) {
        false
    }

    fun callbackResult(intent: Intent): PaymentProtocol.CallbackResult = PaymentProtocol.CallbackResult(
        orderHandle = intent.getStringExtra(PaymentProtocol.EXTRA_ORDER_HANDLE)?.trim().orEmpty(),
        checkoutId = intent.getStringExtra(PaymentProtocol.EXTRA_CHECKOUT_ID)?.trim().orEmpty(),
        paymentId = intent.getStringExtra(PaymentProtocol.EXTRA_PAYMENT_ID)?.trim().orEmpty(),
        status = intent.getStringExtra(PaymentProtocol.EXTRA_STATUS)?.trim()?.lowercase().orEmpty(),
        amount = if (intent.hasExtra(PaymentProtocol.EXTRA_AMOUNT)) {
            intent.getDoubleExtra(PaymentProtocol.EXTRA_AMOUNT, Double.NaN)
        } else Double.NaN,
        version = if (intent.hasExtra(PaymentProtocol.EXTRA_VERSION)) {
            intent.getLongExtra(PaymentProtocol.EXTRA_VERSION, 0L)
        } else 0L,
        receiptId = intent.getStringExtra(PaymentProtocol.EXTRA_RECEIPT_ID)?.trim().orEmpty(),
        idempotencyKey = intent.getStringExtra(PaymentProtocol.EXTRA_IDEMPOTENCY_KEY)?.trim().orEmpty(),
        adjustmentId = intent.getStringExtra(PaymentProtocol.EXTRA_ADJUSTMENT_ID)?.trim().orEmpty(),
    )
}
