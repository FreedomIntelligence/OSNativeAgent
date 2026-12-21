package com.dynamicworld.calendar.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.dynamicworld.calendar.database.CalendarDatabase
import com.dynamicworld.calendar.domain.CalendarDomainService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class CalendarTimeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        scope.launch {
            try {
                CalendarDomainService(
                    context.applicationContext,
                    CalendarDatabase.getDatabase(context),
                ).reconcileTime()
            } catch (e: Exception) {
                Log.e(TAG, "Time reconciliation failed", e)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private const val TAG = "CalendarTimeReceiver"
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
