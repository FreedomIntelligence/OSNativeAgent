package org.osnative.agent.monitor

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.Location
import android.net.Uri
import android.os.BatteryManager
import org.json.JSONArray
import org.json.JSONObject
import org.osnative.agent.core.JsonSupport
import org.osnative.agent.core.PrivacyRedactor
import org.osnative.agent.storage.AgentStore
import org.osnative.agent.storage.MonitorRecord
import java.time.Instant
import java.util.Collections

class MonitorRegistry(
    private val context: Context,
    private val store: AgentStore,
    private val activationEnabled: () -> Boolean,
) {
    @Volatile var eventSink: ((String, JSONObject) -> Unit)? = null
    /** Receives every journaled observation with its buffer sequence, matched or not. */
    @Volatile var observationSink: ((Long, JSONObject) -> Unit)? = null
    private val observations = BoundedObservationBuffer<JSONObject>(OBSERVATION_BUFFER_SIZE)
    private val conditionState = Collections.synchronizedMap(mutableMapOf<String, Boolean>())
    private val recentlySent = Collections.synchronizedMap(object : LinkedHashMap<String, Long>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean = size > 256
    })

    fun register(sessionId: String, arguments: JSONObject): JSONObject {
        val source = arguments.getString("source")
        val eventType = canonicalEventType(source, arguments.getString("event_type"))
        require(source in ALLOWED) { "unsupported monitor source '$source'; allowed sources: ${ALLOWED.keys.joinToString()}" }
        require(isAllowedEventType(source, eventType)) {
            "unsupported event_type '$eventType' for source '$source'; pass the event type without a source prefix. " +
                "Allowed types: ${ALLOWED.getValue(source).joinToString()}" +
                if (source == "app_event") " or a documented callback type" else ""
        }
        val packageName = arguments.optString("package_name").takeIf(String::isNotBlank)
        val rawFilter = arguments.optJSONObject("filter") ?: JSONObject()
        require(rawFilter.length() <= 24) { "monitor filter contains too many fields" }
        val filter = canonicalFilter(source, eventType, rawFilter)
        val unsupportedFields = filter.keys().asSequence().filterNot { isAllowedFilterField(source, it) }.toList()
        require(unsupportedFields.isEmpty()) {
            "Unsupported filter fields for source=$source: ${unsupportedFields.joinToString()}. " +
                (if (source == "app_event") "Use documented public callback fields with safe snake_case names; credentials are not filter fields."
                else "Allowed filter fields: ${FILTER_FIELDS.getValue(source).joinToString()}.") +
                if (unsupportedFields.any { it == "package" || it == "package_name" })
                    " Scope the emitting App with top-level package_name, not filter.package or filter.package_name. filter.package is valid for foreground_app." else ""
        }
        val expiresAt = arguments.opt("expires_at").let { value ->
            when (value) {
                null, JSONObject.NULL, "" -> null
                is Number -> value.toLong()
                is String -> Instant.parse(value).toEpochMilli()
                else -> throw IllegalArgumentException("expires_at is malformed")
            }
        }
        val oneShot = arguments.optBoolean("one_shot", false)
        if (expiresAt != null) require(expiresAt > System.currentTimeMillis()) { "monitor expiry is in the past" }
        val record = synchronized(conditionState) {
            val registered = store.registerMonitor(sessionId, source, eventType, packageName, filter, expiresAt, oneShot)
            if (source == "battery" && eventType == "threshold_crossed") {
                // BATTERY_CHANGED is sticky, but registering a monitor does not
                // register the Service receiver again. Seed this new watch from
                // the current OS state so its first later crossing is not lost.
                val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
                val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
                if (level >= 0 && scale > 0) {
                    val percent = level * 100 / scale
                    val threshold = filter.optInt("threshold_percent", -1)
                    if (percent in 0..100 && threshold in 0..100) {
                        conditionState[registered.id] = if (filter.optString("direction", "below") == "above") {
                            percent >= threshold
                        } else {
                            percent <= threshold
                        }
                    }
                }
            }
            registered
        }
        if (source == "time" && eventType == "deadline_reached") scheduleDeadline(record)
        return monitorJson(record)
    }

    fun remove(sessionId: String, monitorId: String): JSONObject = JSONObject()
        .put("removed", store.removeMonitor(sessionId, monitorId))
        .put("monitor_id", monitorId)

    fun list(sessionId: String): JSONObject = JSONObject().put(
        "monitors",
        JSONArray(store.monitors(sessionId).map(::monitorJson)),
    )

    fun hasSource(source: String): Boolean = store.monitors().any { it.source == source }

    /**
     * Reconcile RTC deadlines after ACTION_TIME_CHANGED/TIMEZONE_CHANGED.
     * This is intentionally idempotent: a hit is persisted before a one-shot
     * monitor is removed, and the event de-duplicator covers an alarm racing
     * the TIME_SET broadcast in the same second.
     */
    fun reconcileDeadlines(now: Long = System.currentTimeMillis()) {
        store.monitors()
            .filter { it.source == "time" && it.eventType == "deadline_reached" }
            .forEach { record ->
                when (
                    DeadlineFilterPolicy.reconcile(
                        record.filter.getLong("deadline_at"),
                        record.lastHitAt,
                        now,
                    )
                ) {
                    DeadlineFilterPolicy.Reconciliation.FIRE -> onEvent(
                        "time",
                        "deadline_reached",
                        context.packageName,
                        JSONObject().put("monitor_id", record.id),
                        "A registered deadline was reached.",
                    )
                    DeadlineFilterPolicy.Reconciliation.SCHEDULE -> scheduleDeadline(record)
                    DeadlineFilterPolicy.Reconciliation.IGNORE -> Unit
                }
            }
    }

    fun onEvent(source: String, eventType: String, packageName: String?, payload: JSONObject, summary: String) {
        if (!activationEnabled()) return
        val now = System.currentTimeMillis()
        val matching = store.monitors().filter { record ->
            record.source == source && eventTypeMatches(record, eventType, payload) &&
                (record.packageName == null || record.packageName == packageName) && matches(record, payload)
        }
        val safeSummary = PrivacyRedactor.text(summary).text.take(1_000)
        // One OS observation, many durable Session deliveries. Every delivery
        // carries the same candidate set so runtime can classify it once,
        // including after reconnect, without a timing-based batching window.
        val observationId = "obs_${JsonSupport.sha256("$source\u0000$eventType\u0000${packageName.orEmpty()}\u0000${JsonSupport.sha256(JsonSupport.canonical(payload))}\u0000$now").take(32)}"
        if (WorldObservationPolicy.journaled(source, eventType)) {
            // The journal is review context for open tasks, not an activation:
            // an unmatched observation never starts a model call by itself.
            val entry = JSONObject()
                .put("observation_id", observationId)
                .put("source", source)
                .put("event_type", eventType)
                .put("package", packageName ?: JSONObject.NULL)
                .put("occurred_at", Instant.ofEpochMilli(now).toString())
                .put("summary", safeSummary)
                .put("observation", minimizePayload(payload))
                .put("monitored", matching.isNotEmpty())
            val sequence = observations.add(entry)
            runCatching { observationSink?.invoke(sequence, entry) }
        }
        if (matching.isEmpty()) return
        val recipients = JSONArray(matching.groupBy(MonitorRecord::sessionId).map { (owner, monitors) ->
            JSONObject().put("session_id", owner).put("monitor_ids", JSONArray(monitors.map(MonitorRecord::id)))
        })
        for ((sessionId, records) in matching.groupBy(MonitorRecord::sessionId)) {
            val record = records.first()
            val identity = "$sessionId\u0000$source\u0000$eventType\u0000${packageName.orEmpty()}\u0000${JsonSupport.sha256(JsonSupport.canonical(payload))}\u0000${now / 1000}"
            val eventId = "evt_${JsonSupport.sha256(identity).take(32)}"
            var duplicate = false
            synchronized(recentlySent) {
                val previous = recentlySent[eventId]
                if (previous != null && now - previous < 60_000) duplicate = true
                else recentlySent[eventId] = now
            }
            if (duplicate) continue
            val body = JSONObject()
                .put("event_id", eventId)
                .put("observation_id", observationId)
                .put("notification_recipients", recipients)
                .put("session_id", sessionId)
                .put("monitor_id", record.id)
                .put("matched_monitor_ids", JSONArray(records.map(MonitorRecord::id)))
                .put("source", source)
                .put("event_type", eventType)
                .put("package", packageName ?: JSONObject.NULL)
                .put("occurred_at", Instant.ofEpochMilli(now).toString())
                .put("summary", safeSummary)
                .put("observation", minimizePayload(payload))
            // Persist before disabling one-shot monitors. Receivers can fire
            // while RuntimeClientService is cold; the service will replay this
            // encrypted outbox row after reconnect.
            store.commitMonitorEvent(
                eventId,
                sessionId,
                body,
                records.map(MonitorRecord::id),
                records.filter(MonitorRecord::oneShot).map(MonitorRecord::id),
                now,
                EVENT_TTL_MS,
            )
            // Delivery notification is best-effort; the committed outbox row
            // is authoritative and survives a Service teardown race.
            runCatching { eventSink?.invoke(eventId, body) }
        }
    }

    /** Recent journal entries for a reconnect replay; the runtime de-duplicates by observation_id. */
    fun recentObservations(): List<Pair<Long, JSONObject>> = observations.snapshot()

    fun clearTransientState() {
        conditionState.clear()
        recentlySent.clear()
        observations.clear()
    }

    private fun matches(record: MonitorRecord, payload: JSONObject): Boolean {
        val filter = record.filter
        if (filter.length() == 0) return true
        return filter.keys().asSequence().all { key ->
            val expected = filter.opt(key)
            when (key) {
                "text_pattern" -> payload.optString("text").contains(expected.toString(), ignoreCase = true)
                "threshold_percent" -> {
                    val actual = payload.optInt("percent", -1)
                    val threshold = (expected as? Number)?.toInt() ?: return@all false
                    when (filter.optString("direction", "below")) {
                        "above" -> actual >= threshold
                        else -> actual <= threshold
                    }
                }
                "radius_m" -> monitorRegionFilterMatches(record.source, record.eventType, regionContains(filter, payload))
                "latitude", "longitude", "direction", "deadline_at" -> true
                else -> payload.has(key) && payload.opt(key).toString() == expected.toString()
            }
        }
    }

    private fun eventTypeMatches(record: MonitorRecord, incomingType: String, payload: JSONObject): Boolean {
        if (record.source == "time" && record.eventType == "deadline_reached" && incomingType == "deadline_reached") {
            return DeadlineFilterPolicy.matchesMonitor(
                record.id,
                payload.optString("monitor_id").takeIf(String::isNotBlank),
                record.lastHitAt,
            )
        }
        if (record.source == "location" && incomingType == "changed" &&
            record.eventType in setOf("region_entered", "region_exited")) {
            val inside = regionContains(record.filter, payload)
            val previous = synchronized(conditionState) { conditionState.put(record.id, inside) }
            return monitorRegionCrossingMatches(record.eventType, previous, inside)
        }
        if (record.source == "battery" && record.eventType == "threshold_crossed" && incomingType == "threshold_crossed") {
            val threshold = record.filter.optInt("threshold_percent", -1)
            if (threshold !in 0..100) return false
            val above = record.filter.optString("direction", "below") == "above"
            val satisfied = if (above) payload.optInt("percent", -1) >= threshold else payload.optInt("percent", 101) <= threshold
            val previous = synchronized(conditionState) { conditionState.put(record.id, satisfied) }
            return satisfied && previous == false
        }
        return monitorEventTypeMatches(record.source, record.eventType, incomingType)
    }

    private fun regionContains(filter: JSONObject, payload: JSONObject): Boolean {
        if (!filter.has("latitude") || !filter.has("longitude") || !filter.has("radius_m")) return false
        if (!payload.has("latitude") || !payload.has("longitude")) return false
        val radius = filter.optDouble("radius_m", -1.0)
        if (radius <= 0.0 || radius > 100_000.0) return false
        val distance = FloatArray(1)
        Location.distanceBetween(
            filter.optDouble("latitude"), filter.optDouble("longitude"),
            payload.optDouble("latitude"), payload.optDouble("longitude"), distance,
        )
        return distance[0] <= radius
    }

    private fun minimizePayload(payload: JSONObject): JSONObject = JSONObject().apply {
        for (key in payload.keys().asSequence().take(24)) if (isSafeEventField(key) && payload.has(key)) {
            val value = payload.opt(key)
            when (value) {
                is String -> put(key, PrivacyRedactor.text(value).text.take(500))
                is Number, is Boolean, JSONObject.NULL -> put(key, value)
            }
        }
    }

    private fun scheduleDeadline(record: MonitorRecord) {
        val deadline = record.filter.getLong("deadline_at")
        if (deadline <= System.currentTimeMillis()) return
        val alarm = context.getSystemService(AlarmManager::class.java) ?: return
        val intent = Intent(context, AlarmReceiver::class.java)
            .setData(Uri.parse("osnative://monitor/deadline/${Uri.encode(record.id)}"))
            .putExtra("monitor_id", record.id)
        val pending = PendingIntent.getBroadcast(
            context,
            record.id.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        if (alarm.canScheduleExactAlarms()) alarm.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, deadline, pending)
        else alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, deadline, pending)
    }

    private fun canonicalFilter(
        source: String,
        eventType: String,
        filter: JSONObject,
    ): JSONObject {
        if (source == "battery" && eventType == "threshold_crossed") {
            val threshold = filter.opt("threshold_percent")
            require(threshold is Number && threshold.toDouble().isFinite() &&
                threshold.toDouble() in 0.0..100.0 && threshold.toDouble() == threshold.toInt().toDouble()) {
                "battery threshold_percent must be an integer from 0 to 100"
            }
            require(!filter.has("direction") || filter.opt("direction") in setOf("above", "below")) {
                "battery direction must be above or below"
            }
        }
        if (source != "time" || eventType != "deadline_reached") return filter
        val values = LinkedHashMap<String, Any?>()
        filter.keys().forEach { key ->
            values[key] = if (filter.isNull(key)) null else filter.opt(key)
        }
        return JSONObject().apply {
            DeadlineFilterPolicy.canonicalize(values, System.currentTimeMillis()).forEach { (key, value) ->
                put(key, value ?: JSONObject.NULL)
            }
        }
    }

    private fun monitorJson(record: MonitorRecord): JSONObject = JSONObject()
        .put("monitor_id", record.id)
        .put("session_id", record.sessionId)
        .put("source", record.source)
        .put("event_type", record.eventType)
        .put("package_name", record.packageName ?: JSONObject.NULL)
        .put("filter", record.filter)
        .put("enabled", record.enabled)
        .put("one_shot", record.oneShot)
        .put("created_at", Instant.ofEpochMilli(record.createdAt).toString())
        .put("expires_at", record.expiresAt?.let { Instant.ofEpochMilli(it).toString() } ?: JSONObject.NULL)
        .put("last_hit_at", record.lastHitAt?.let { Instant.ofEpochMilli(it).toString() } ?: JSONObject.NULL)

    companion object {
        private const val EVENT_TTL_MS = 24 * 60 * 60_000L
        private const val OBSERVATION_BUFFER_SIZE = 200
        private val ALLOWED = mapOf(
            "notification" to setOf("changed", "posted", "updated", "removed", "action_available"),
            "battery" to setOf("low", "okay", "charging_changed", "threshold_crossed"),
            "power" to setOf("power_save_changed"),
            "network" to setOf("available", "lost", "capabilities_changed"),
            "screen" to setOf("interactive", "locked", "unlocked_by_user"),
            "foreground_app" to setOf("package_changed"),
            "location" to setOf("changed", "region_entered", "region_exited"),
            "time" to setOf("deadline_reached"),
            "app_event" to setOf("media_added", "media_deleted", "media_replaced", "order_status_changed", "price_changed", "stock_changed", "message_received", "calendar_changed", "payment_status_changed", "state_changed"),
        )
        private val FILTER_FIELDS = mapOf(
            "notification" to setOf("channel", "text_pattern", "notification_handle", "entity_id", "change_type"),
            "battery" to setOf("threshold_percent", "direction"),
            "power" to setOf("state"),
            "network" to setOf("transport", "validated"),
            "screen" to setOf("state"),
            "foreground_app" to setOf("package"),
            "location" to setOf("latitude", "longitude", "radius_m", "entity_handle"),
            "time" to setOf("deadline_at"),
            "app_event" to setOf("entity_handle", "resource_version", "state", "operation_id"),
        )
        private fun isAllowedEventType(source: String, eventType: String): Boolean =
            if (source == "app_event") eventType.matches(Regex("[a-z][a-z0-9_.-]{0,63}"))
            else eventType in ALLOWED.getValue(source)

        private fun canonicalEventType(source: String, eventType: String): String = when {
            source == "foreground_app" && eventType == "changed" -> "package_changed"
            else -> eventType
        }

        private fun isAllowedFilterField(source: String, field: String): Boolean =
            if (source == "app_event") isSafeEventField(field)
            else field in FILTER_FIELDS.getValue(source)

        private fun isSafeEventField(field: String): Boolean =
            field.matches(Regex("[a-z][a-z0-9_]{0,63}")) &&
                listOf("password", "passwd", "secret", "token", "cookie", "authorization", "card", "otp")
                    .none { forbidden -> field.contains(forbidden) }
    }
}

/**
 * Keep the model-facing subscription coarse without weakening package scoping.
 * A notification change means a new or replaced notification; removal and
 * action availability remain explicit because they imply different work.
 * App callbacks are already scoped by the registered package, so `changed`
 * deliberately avoids requiring a model to guess an App-private event name.
 */
internal fun monitorEventTypeMatches(
    source: String,
    registeredType: String,
    incomingType: String,
): Boolean = when {
    source == "notification" && registeredType == "changed" ->
        incomingType == "posted" || incomingType == "updated"
    source == "app_event" && registeredType == "changed" -> true
    else -> registeredType == incomingType
}

internal fun monitorRegionCrossingMatches(registeredType: String, previous: Boolean?, inside: Boolean): Boolean =
    previous != null && previous != inside &&
        ((inside && registeredType == "region_entered") || (!inside && registeredType == "region_exited"))

/** An exit has already crossed the boundary; requiring an inside sample would discard it. */
internal fun monitorRegionFilterMatches(source: String, registeredType: String, inside: Boolean): Boolean =
    if (source == "location" && registeredType == "region_exited") !inside else inside
