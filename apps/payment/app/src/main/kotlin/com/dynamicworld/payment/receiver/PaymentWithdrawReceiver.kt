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

/** Signature permission and Android sender attestation bind withdrawal to merchant. */
class PaymentWithdrawReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != PaymentProtocol.ACTION_WITHDRAW) return
        val request = PaymentProtocol.WithdrawRequest(
            idempotencyKey = intent.getStringExtra(PaymentProtocol.EXTRA_IDEMPOTENCY_KEY).orEmpty(),
            sourceApp = intent.getStringExtra(PaymentProtocol.EXTRA_SOURCE_APP).orEmpty(),
            orderHandle = intent.getStringExtra(PaymentProtocol.EXTRA_ORDER_HANDLE).orEmpty(),
            reason = intent.getStringExtra(PaymentProtocol.EXTRA_REASON).orEmpty(),
        )
        val sender = PaymentProtocol.SenderIdentity(Build.VERSION.SDK_INT,
            if (Build.VERSION.SDK_INT >= 34) sentFromPackage else null)
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                when (val outcome = PaymentDomainService(context.applicationContext).withdraw(request, sender)) {
                    is PaymentDomainService.WithdrawOutcome.Acknowledged -> Log.i("PaymentWithdraw",
                        "outcome=${outcome.result.outcome} replayed=${outcome.replayed} receipt=${outcome.receipt.receipt_id}")
                    is PaymentDomainService.WithdrawOutcome.Rejected -> Log.w("PaymentWithdraw", "rejected code=${outcome.code}")
                }
            } catch (error: Exception) {
                Log.e("PaymentWithdraw", "withdraw failed", error)
            } finally {
                pending.finish()
            }
        }
    }
}
