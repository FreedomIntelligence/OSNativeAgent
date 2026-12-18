package com.dynamicworld.payment.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.dynamicworld.payment.domain.PaymentDomainService
import com.dynamicworld.paymentprotocol.PaymentProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Signature-protected merchant refund; ticket adjustments carry a stable revision id. */
class PaymentRefundReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != PaymentProtocol.ACTION_REFUND) return
        val request = PaymentProtocol.RefundRequest(
            idempotencyKey = intent.getStringExtra(PaymentProtocol.EXTRA_IDEMPOTENCY_KEY).orEmpty(),
            sourceApp = intent.getStringExtra(PaymentProtocol.EXTRA_SOURCE_APP).orEmpty(),
            orderHandle = intent.getStringExtra(PaymentProtocol.EXTRA_ORDER_HANDLE).orEmpty(),
            amount = intent.getDoubleExtra(PaymentProtocol.EXTRA_AMOUNT, Double.NaN),
            reason = intent.getStringExtra(PaymentProtocol.EXTRA_REASON).orEmpty(),
            adjustmentId = intent.getStringExtra(PaymentProtocol.EXTRA_ADJUSTMENT_ID).orEmpty(),
        )
        val sender = PaymentProtocol.SenderIdentity(
            platformApi = Build.VERSION.SDK_INT,
            packageName = if (Build.VERSION.SDK_INT >= 34) sentFromPackage else null,
        )
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                when (val result = PaymentDomainService(context.applicationContext).refund(request, sender)) {
                    is PaymentDomainService.RefundOutcome.Committed ->
                        Log.i(TAG, "refunded payment=${result.payment.payment_id}")
                    is PaymentDomainService.RefundOutcome.Replayed ->
                        Log.i(TAG, "replayed payment=${result.payment.payment_id}")
                    is PaymentDomainService.RefundOutcome.Rejected ->
                        Log.w(TAG, "rejected code=${result.code}")
                }
            } catch (error: Exception) {
                Log.e(TAG, "refund failed", error)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private const val TAG = "PaymentRefund"
    }
}
