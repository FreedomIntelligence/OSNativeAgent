package com.dynamicworld.payment

import android.app.BroadcastOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import com.dynamicworld.payment.database.entities.OperationReceipt
import com.dynamicworld.payment.database.entities.Payment
import com.dynamicworld.payment.database.entities.PendingPayment
import com.dynamicworld.paymentprotocol.PaymentProtocol
import com.dynamicworld.paymentprotocol.PaymentIntents

/** Sends a committed result only to the source's explicit, allowlisted component. */
object PaymentCallbackDispatcher {
    fun dispatch(
        context: Context,
        checkout: PendingPayment,
        payment: Payment,
        receipt: OperationReceipt,
        adjustmentId: String = "",
    ): Boolean {
        return dispatchStatus(
            context = context,
            checkout = checkout,
            status = payment.status,
            receipt = receipt,
            paymentId = payment.payment_id,
            amount = payment.amount,
            version = payment.version,
            adjustmentId = adjustmentId,
        )
    }

    fun dispatchStatus(
        context: Context,
        checkout: PendingPayment,
        status: String,
        receipt: OperationReceipt,
        paymentId: String = PaymentProtocol.paymentId(checkout.checkout_id),
        amount: Double = checkout.amount,
        version: Long = checkout.version,
        adjustmentId: String = "",
    ): Boolean {
        val spec = PaymentProtocol.callbackSpecs[checkout.source_app] ?: return false
        val callbackStatus = when (status) {
            "completed" -> "paid"
            "expired" -> "failed"
            else -> status.lowercase()
        }
        val component = ComponentName(spec.packageName, spec.receiverClassName)
        val receiverInfo = try {
            @Suppress("DEPRECATION")
            context.packageManager.getReceiverInfo(component, 0)
        } catch (_: PackageManager.NameNotFoundException) {
            return false
        }
        if (receiverInfo.permission != PaymentProtocol.INTERNAL_PAYMENT_PERMISSION) return false
        val intent = Intent(spec.action).apply {
            this.component = component
            putExtra(PaymentProtocol.EXTRA_CHECKOUT_ID, checkout.checkout_id)
            putExtra(PaymentProtocol.EXTRA_ORDER_HANDLE, checkout.order_handle)
            putExtra(PaymentProtocol.EXTRA_PAYMENT_ID, paymentId)
            putExtra(PaymentProtocol.EXTRA_STATUS, callbackStatus)
            putExtra(PaymentProtocol.EXTRA_AMOUNT, amount)
            putExtra(PaymentProtocol.EXTRA_VERSION, version)
            putExtra(PaymentProtocol.EXTRA_RECEIPT_ID, receipt.receipt_id)
            putExtra(PaymentProtocol.EXTRA_ADJUSTMENT_ID, adjustmentId)
            putExtra(
                PaymentProtocol.EXTRA_IDEMPOTENCY_KEY,
                PaymentProtocol.callbackIdempotencyKey(paymentId, version, callbackStatus),
            )
        }
        return try {
            if (Build.VERSION.SDK_INT >= 34) {
                val options = BroadcastOptions.makeBasic()
                    .setShareIdentityEnabled(true)
                    .toBundle()
                context.sendBroadcast(intent, PaymentProtocol.INTERNAL_PAYMENT_PERMISSION, options)
            } else {
                context.sendBroadcast(intent, PaymentProtocol.INTERNAL_PAYMENT_PERMISSION)
            }
            true
        } catch (error: Exception) {
            android.util.Log.e("PaymentCallback", "payment result dispatch failed", error)
            false
        }
    }
    /** A withdrawal ACK is not a payment/refund result and never invents money. */
    fun dispatchWithdrawal(context: Context, sourceApp: String, result: PaymentProtocol.WithdrawResult): Boolean {
        val spec = PaymentProtocol.callbackSpecs[sourceApp] ?: return false
        val component = ComponentName(spec.packageName, spec.receiverClassName)
        val receiver = try {
            @Suppress("DEPRECATION")
            context.packageManager.getReceiverInfo(component, 0)
        } catch (_: PackageManager.NameNotFoundException) { return false }
        if (receiver.permission != PaymentProtocol.INTERNAL_PAYMENT_PERMISSION) return false
        val intent = Intent(PaymentProtocol.withdrawResultAction(sourceApp)).apply {
            this.component = component
            putExtra(PaymentProtocol.EXTRA_ORDER_HANDLE, result.orderHandle)
            putExtra(PaymentProtocol.EXTRA_IDEMPOTENCY_KEY, result.idempotencyKey)
            putExtra(PaymentProtocol.EXTRA_RECEIPT_ID, result.receiptId)
            putExtra(PaymentProtocol.EXTRA_WITHDRAW_OUTCOME, result.outcome)
        }
        return PaymentIntents.send(context, intent)
    }

}
