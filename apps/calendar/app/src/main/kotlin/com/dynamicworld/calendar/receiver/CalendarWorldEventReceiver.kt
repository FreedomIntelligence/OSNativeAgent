package com.dynamicworld.calendar.receiver

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.google.gson.Gson
import com.dynamicworld.calendar.database.CalendarDatabase
import com.dynamicworld.calendar.domain.CalendarDomainService
import com.dynamicworld.calendar.domain.CalendarWorldEvent
import com.dynamicworld.dynamicworld.WorldEventTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Host-side ADB calendar sync; never registered as an Agent tool. */
class CalendarWorldEventReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val json = WorldEventTransport.readJson(intent)
        if (json == null) {
            Log.e(TAG, "Missing event_json/event_b64")
            resultCode = Activity.RESULT_CANCELED
            resultData = "calendar_event_missing_payload"
            return
        }
        val pending = goAsync()
        scope.launch {
            try {
                val world = Gson().fromJson(json, CalendarWorldEvent::class.java)
                val receipt = CalendarDomainService(
                    context.applicationContext,
                    CalendarDatabase.getDatabase(context),
                ).applyWorldEvent(world)
                if (receipt.status == "succeeded") {
                    Log.i(TAG, "Applied ${world.eventId}: $receipt")
                    pending.setResultCode(Activity.RESULT_OK)
                    pending.setResultData("calendar_event_applied")
                } else {
                    Log.w(TAG, "Rejected ${world.eventId}: $receipt")
                    pending.setResultCode(Activity.RESULT_CANCELED)
                    pending.setResultData("calendar_event_rejected:${receipt.error.ifBlank { receipt.status }}")
                }
            } catch (e: Exception) {
                Log.e(TAG, "World event failed", e)
                pending.setResultCode(Activity.RESULT_CANCELED)
                pending.setResultData("calendar_event_rejected:${e::class.java.simpleName}")
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private const val TAG = "CalendarWorldReceiver"
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
