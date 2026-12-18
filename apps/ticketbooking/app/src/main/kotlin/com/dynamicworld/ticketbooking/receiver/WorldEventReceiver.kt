package com.dynamicworld.ticketbooking.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.google.gson.Gson
import com.dynamicworld.dynamicworld.WorldEventTransport
import com.dynamicworld.ticketbooking.database.TicketDatabase
import com.dynamicworld.ticketbooking.domain.TicketDomainService
import com.dynamicworld.ticketbooking.domain.TicketWorldEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** World transition endpoint invoked directly by the Python/ADB evaluator. */
class WorldEventReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val json = WorldEventTransport.readJson(intent)
        if (json == null) {
            Log.e(TAG, "Missing event_json/event_b64")
            return
        }
        val pending = goAsync()
        scope.launch {
            try {
                val event = Gson().fromJson(json, TicketWorldEvent::class.java)
                val result = TicketDomainService(
                    context.applicationContext,
                    TicketDatabase.getDatabase(context),
                ).applyWorldEvent(event)
                Log.i(TAG, "Applied ${event.eventId}: $result")
            } catch (e: Exception) {
                Log.e(TAG, "World event failed", e)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private const val TAG = "TicketWorldReceiver"
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
