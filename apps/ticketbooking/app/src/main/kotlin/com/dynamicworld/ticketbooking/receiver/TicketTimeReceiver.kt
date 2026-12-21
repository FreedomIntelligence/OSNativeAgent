package com.dynamicworld.ticketbooking.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.dynamicworld.ticketbooking.database.TicketDatabase
import com.dynamicworld.ticketbooking.domain.TicketDomainService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Private AlarmManager callback that advances trips while no UI/agent is running. */
class TicketTimeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        scope.launch {
            try {
                val database = TicketDatabase.getDatabase(context)
                val service = TicketDomainService(
                    context.applicationContext,
                    database,
                )
                val logicalNow = service.currentLogicalTime()
                if (logicalNow == null) {
                    Log.w(TAG, "Ignoring time callback before scenario clock is initialized")
                } else {
                    service.reconcileTime(now = logicalNow)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Time reconciliation failed", e)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private const val TAG = "TicketTimeReceiver"
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
