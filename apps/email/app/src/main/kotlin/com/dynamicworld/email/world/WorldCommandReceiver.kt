package com.dynamicworld.email.world

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Base64
import com.dynamicworld.email.domain.EmailRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONObject

/** Protected by android.permission.DUMP in the manifest, for shell event delivery. */
class WorldCommandReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != "com.dynamicworld.email.WORLD_EVENT") return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val encoded = intent.getStringExtra("payload_b64") ?: throw IllegalArgumentException("missing payload_b64")
                val event = JSONObject(String(Base64.decode(encoded, Base64.NO_WRAP), Charsets.UTF_8))
                val receipt = EmailRepository.get(context).applyEvent(event)
                if (!receipt.has("error") && receipt.optBoolean("ok", true)) EmailNotifications.handle(context, event, receipt)
            } catch (failure: Exception) {
                android.util.Log.e("EmailWorld", "World event rejected", failure)
            } finally { pending.finish() }
        }
    }
}
