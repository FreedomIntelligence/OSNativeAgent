package com.dynamicworld.fooddelivery.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.google.gson.Gson
import com.dynamicworld.dynamicworld.WorldEventTransport
import com.dynamicworld.fooddelivery.database.FoodDeliveryDatabase
import com.dynamicworld.fooddelivery.domain.FoodDomainService
import com.dynamicworld.fooddelivery.domain.FoodWorldEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Evaluator-only fact injection. Agent activation comes from the resulting OS notification. */
class FoodWorldEventReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val raw = WorldEventTransport.readJson(intent)
        if (raw == null) {
            Log.e(TAG, "Missing event_json/event_b64")
            return
        }
        val pending = goAsync()
        scope.launch {
            try {
                val event = Gson().fromJson(raw, FoodWorldEvent::class.java)
                val receipt = FoodDomainService(
                    context.applicationContext,
                    FoodDeliveryDatabase.getDatabase(context),
                ).applyWorldEvent(event)
                Log.i(TAG, "Applied ${event.eventId}: $receipt")
            } catch (e: Exception) {
                Log.e(TAG, "World event failed", e)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private const val TAG = "FoodWorldReceiver"
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
