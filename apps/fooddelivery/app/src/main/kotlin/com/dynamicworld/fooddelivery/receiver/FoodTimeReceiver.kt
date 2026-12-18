package com.dynamicworld.fooddelivery.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.dynamicworld.fooddelivery.database.FoodDeliveryDatabase
import com.dynamicworld.fooddelivery.domain.FoodDomainService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Private AlarmManager callback that advances real persisted orders off-screen. */
class FoodTimeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        scope.launch {
            try {
                FoodDomainService(
                    context.applicationContext,
                    FoodDeliveryDatabase.getDatabase(context),
                ).reconcileScheduledWake()
            } catch (e: Exception) {
                Log.e(TAG, "Order time reconciliation failed", e)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private const val TAG = "FoodTimeReceiver"
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
