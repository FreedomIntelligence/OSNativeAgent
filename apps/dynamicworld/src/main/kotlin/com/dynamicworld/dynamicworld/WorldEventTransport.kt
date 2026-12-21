package com.dynamicworld.dynamicworld

import android.content.Intent
import android.util.Base64

/** Evaluator/world transport only. Agent-visible tools must never expose it. */
object WorldEventTransport {
    fun readJson(intent: Intent): String? {
        intent.getStringExtra("event_json")?.takeIf { it.isNotBlank() }?.let { return it }
        val encoded = intent.getStringExtra("event_b64")
            ?: intent.getStringExtra("payload_b64")
            ?: return null
        return runCatching {
            String(Base64.decode(encoded, Base64.DEFAULT), Charsets.UTF_8)
        }.getOrNull()
    }

    fun ledgerKey(eventId: String): String = "world_event:${eventId.trim()}"
}
