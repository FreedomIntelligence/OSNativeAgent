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

/** Signature-protected business entry point for creating a checkout. */
class PaymentInitiateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != PaymentProtocol.ACTION_INITIATE) return
        val request = PaymentProtocol.InitiateRequest(
            idempotencyKey = intent.getStringExtra(PaymentProtocol.EXTRA_IDEMPOTENCY_KEY).orEmpty(),
            sourceApp = intent.getStringExtra(PaymentProtocol.EXTRA_SOURCE_APP).orEmpty(),
            orderHandle = intent.getStringExtra(PaymentProtocol.EXTRA_ORDER_HANDLE).orEmpty(),
            merchant = intent.getStringExtra(PaymentProtocol.EXTRA_MERCHANT).orEmpty(),
            amount = intent.getDoubleExtra(PaymentProtocol.EXTRA_AMOUNT, Double.NaN),
            typicalAmount = intent.getDoubleExtra(PaymentProtocol.EXTRA_TYPICAL_AMOUNT, 0.0),
            orderSummary = intent.getStringExtra(PaymentProtocol.EXTRA_ORDER_SUMMARY).orEmpty(),
        )
        val sender = PaymentProtocol.SenderIdentity(
            platformApi = Build.VERSION.SDK_INT,
            packageName = if (Build.VERSION.SDK_INT >= 34) sentFromPackage else null,
        )
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                when (val outcome = PaymentDomainService(context.applicationContext).initiate(
                    request,
                    sender,
                )) {
                    is PaymentDomainService.InitiateOutcome.Accepted ->
                        Log.i(TAG, "accepted checkout=${outcome.checkout.checkout_id}")
                    is PaymentDomainService.InitiateOutcome.Replayed ->
                        Log.i(TAG, "replayed checkout=${outcome.checkout.checkout_id}")
                    is PaymentDomainService.InitiateOutcome.Rejected ->
                        Log.w(TAG, "rejected code=${outcome.code} receipt=${outcome.receipt.receipt_id}")
                }
            } catch (error: Exception) {
                Log.e(TAG, "initiate failed", error)
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        private const val TAG = "PaymentInitiate"
    }
}
