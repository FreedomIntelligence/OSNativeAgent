package com.dynamicworld.payment.receiver

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.dynamicworld.dynamicworld.WorldEventTransport
import com.dynamicworld.payment.domain.PaymentDomainService
import com.dynamicworld.payment.domain.PaymentWorldEvent
import com.google.gson.Gson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Evaluator-only payment processor/expiry change; never registered as an Agent tool. */
class PaymentWorldEventReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val json = WorldEventTransport.readJson(intent)
        if (json == null) {
            Log.e(TAG, "Missing event_json/event_b64")
            return
        }
        val pending = goAsync()
        scope.launch {
            try {
                val event = Gson().fromJson(json, PaymentWorldEvent::class.java)
                val result = PaymentDomainService(context.applicationContext).applyWorldEvent(event)
                if (result is PaymentDomainService.WorldEventOutcome.Rejected) {
                    throw IllegalArgumentException("payment_world_rejected:${result.code}")
                }
                Log.i(TAG, "Applied ${event.eventId}: $result")
                pending.setResultCode(Activity.RESULT_OK)
                pending.setResultData("payment_applied")
            } catch (error: Exception) {
                Log.e(TAG, "Payment world event failed", error)
                pending.setResultCode(Activity.RESULT_CANCELED)
                pending.setResultData("payment_rejected:${error::class.java.simpleName}")
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private const val TAG = "PaymentWorldEvent"
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
