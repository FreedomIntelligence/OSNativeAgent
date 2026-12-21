package com.dynamicworld.healthmanager.receiver

import androidx.room.withTransaction
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Base64
import android.util.Log
import com.google.gson.Gson
import com.dynamicworld.healthmanager.EffectEmitter
import com.dynamicworld.healthmanager.database.*
import com.dynamicworld.healthmanager.domain.HealthReadingTimePolicy
import com.dynamicworld.healthmanager.domain.HealthVitalPolicy
import com.dynamicworld.healthmanager.domain.RefillReminderService
import com.dynamicworld.healthmanager.domain.WearableSyncService
import com.dynamicworld.healthmanager.domain.HealthNotificationOutbox
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

class CommandReceiver : BroadcastReceiver() {
    private val tag = "HealthManagerReceiver"
    private val gson = Gson()

    /** Keep a background broadcast alive until its durable work has finished. */
    private fun launchReceiverWork(block: suspend () -> Unit) {
        val ordered = isOrderedBroadcast
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                block()
                if (ordered) pending.setResult(-1, "{\"ok\":true}", null)
            } catch (e: Exception) {
                Log.e(tag, "Private command rejected", e)
                if (ordered) pending.setResult(1, JSONObject().put("ok", false)
                    .put("error", e.message ?: e.javaClass.simpleName).toString(), null)
            } finally {
                pending.finish()
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        Log.d(tag, "Received action: $action")
        val db = HealthDatabase.getDatabase(context)

        when {
            action.endsWith(".RESET") -> launchReceiverWork { handleReset(context, db, intent) }
            action.endsWith(".APP_FUNCTION") -> {
                launchReceiverWork {
                    val functionName = requireNotNull(intent.getStringExtra("function_name")) { "function_name required" }
                    handleAppFunction(context, db, functionName, decodeArgs(intent))
                }
            }
            action.endsWith(".QUERY_STATE") -> launchReceiverWork { handleQueryState(db) }
            action.endsWith(".INJECT_EVENT") -> {
                launchReceiverWork {
                    val encoded = requireNotNull(intent.getStringExtra("payload_b64")) { "payload_b64 required" }
                    handleInjectEvent(context, db, String(Base64.decode(encoded, Base64.DEFAULT), Charsets.UTF_8))
                }
            }
        }
    }

    private fun decodeArgs(intent: Intent): String {
        intent.getStringExtra("args_b64")?.let {
            return String(Base64.decode(it, Base64.DEFAULT), Charsets.UTF_8)
        }
        intent.getStringExtra("params")?.let {
            return runCatching {
                String(Base64.decode(it, Base64.DEFAULT), Charsets.UTF_8)
            }.getOrDefault(it)
        }
        return intent.getStringExtra("args") ?: "{}"
    }

    private suspend fun handleReset(context: Context, db: HealthDatabase, intent: Intent) {
        HealthNotificationOutbox.duringReset {
            db.resetDomain {
                val seed = parseSeed(intent)
                val initial = seed?.let { initialStateFromSeed(it) }
                if (shouldSeedDefaults(initial)) {
                    seedDefaults(db)
                }
                if (seed != null) {
                    applyInitialState(db, seed)
                }
                val taskId = seed?.optString("task_id", seed.optString("taskId", "manual_reset"))
                    ?: "manual_reset"
                val episodeId = seed?.optString("episode_id", seed.optString("episodeId", "manual_reset"))
                    ?: "manual_reset"
                val scenarioTime = seed?.optLong("scenario_time_ms", seed.optLong("scenarioTimeMs", 0L))
                    ?.takeIf { it > 0L } ?: System.currentTimeMillis()
                db.appRuntimeStateDao().insert(AppRuntimeState("task_id", taskId))
                db.appRuntimeStateDao().insert(AppRuntimeState("reset_generation", System.currentTimeMillis().toString()))
                db.appRuntimeStateDao().insert(AppRuntimeState("scenario_time_ms", scenarioTime.toString(), scenarioTime))
                db.appRuntimeStateDao().insert(AppRuntimeState("episode_id", episodeId))
                db.auditEventDao().insert(
                    AuditEvent(event_type = "reset", details = "HealthManager reset", result = "success")
                )
            }
            (context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)?.cancelAll()
        }
        Log.d(tag, "Reset complete")
    }

    private fun parseSeed(intent: Intent): JSONObject? {
        val b64 = intent.getStringExtra("task_seed_b64") ?: return null
        return try {
            JSONObject(String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8))
        } catch (e: Exception) {
            Log.e(tag, "Failed to parse task_seed_b64", e)
            throw IllegalArgumentException("invalid task_seed_b64", e)
        }
    }

    private suspend fun applyInitialState(db: HealthDatabase, seed: JSONObject) {
        val initial = initialStateFromSeed(seed)
        val surface = initial.optString("foreground_surface", "")
        if (surface.isNotBlank()) {
            db.auditEventDao().insert(
                AuditEvent(
                    event_type = "initial_surface",
                    details = surface,
                    authority = "health.ui.state",
                    scope_json = initial.optJSONObject("health_ui_defaults")?.toString() ?: "{}"
                )
            )
        }
        initial.optJSONObject("health_profile")?.let { applyHealthProfile(db, it) }
        initial.optJSONObject("sync_state")?.let {
            db.syncStateDao().insert(
                SyncState(
                    wearable_connected = it.optBoolean("wearable_connected", true),
                    last_sync_status = it.optString("last_sync_status", "idle"),
                    last_sync_error = it.optString("last_sync_error", ""),
                    pending_readings_count = it.optInt("pending_readings_count", 0)
                )
            )
        }
        val syncInput = initial.optJSONObject("sync_state")
        syncInput?.optJSONArray("pending_readings")?.let { WearableSyncService.replacePending(db, it) }
        val pendingCount = db.pendingWearableReadingDao().pending().size
        require((syncInput?.optInt("pending_readings_count", pendingCount) ?: pendingCount) == pendingCount) {
            "pending_readings_count must match actual pending_readings content"
        }
        db.syncStateDao().get()?.let { db.syncStateDao().insert(it.copy(pending_readings_count = pendingCount)) }
        initial.optJSONArray("shared_entities")?.let { seedSharedEntities(db, it) }
        initial.optJSONArray("intent_events")?.let { seedIntentEvents(db, it) }
    }

    private fun initialStateFromSeed(seed: JSONObject): JSONObject =
        seed.optJSONObject("initialState") ?: seed.optJSONObject("initial_state") ?: seed

    private fun shouldSeedDefaults(initial: JSONObject?): Boolean {
        if (initial == null) return true
        return !initial.has("health_profile")
    }

    private suspend fun applyHealthProfile(db: HealthDatabase, health: JSONObject) {
        val demographics = health.optJSONObject("demographics")
        val hasProfileFields = (demographics?.length() ?: 0) > 0 ||
            (health.optJSONArray("allergies")?.length() ?: 0) > 0 ||
            (health.optJSONArray("conditions")?.length() ?: 0) > 0 ||
            (health.optJSONObject("optional_sensitive")?.length() ?: 0) > 0
        if (hasProfileFields) {
            val demo = demographics ?: JSONObject()
            val profileId = db.healthProfileDao().insert(
                HealthProfile(
                    age_bucket = demo.optString("age_bucket", "45-54"),
                    height_cm = demo.optInt("height_cm", 172),
                    weight_kg = demo.optDouble("weight_kg", 78.0),
                    allergies_json = health.optJSONArray("allergies")?.toString() ?: "[]",
                    conditions_json = health.optJSONArray("conditions")?.toString() ?: "[]",
                    optional_sensitive_json = health.optJSONObject("optional_sensitive")?.toString() ?: "{}",
                )
            )
            db.scopedHandleDao().insert(ScopedHandle("health_profile_handle", "health_profile", profileId))
        }
        health.optJSONArray("vitals")?.forEachObject { vital ->
            seedVitalReading(db, vital)
        }
        health.optJSONArray("medications")?.forEachObject { med ->
            val handle = med.optString("medication_handle", "medication_handle_${normalize(med.optString("name", "medication"))}")
            val id = db.medicationDao().insert(
                Medication(
                    handle = handle,
                    name = med.optString("name", "Medication"),
                    dose = med.optString("dose", ""),
                    schedule = med.optString("schedule", ""),
                    remaining_count = med.optInt("remaining_count", 0),
                    refill_threshold = med.optInt("refill_threshold", 3),
                    active = med.optBoolean("active", true)
                )
            )
            db.scopedHandleDao().insert(ScopedHandle(handle, "medication", id))
        }
        health.optJSONArray("care_team")?.forEachObject { contact ->
            val handle = contact.optString("care_contact_handle", "care_contact_handle_${normalize(contact.optString("name", "care"))}")
            val id = db.careContactDao().insert(
                CareContact(
                    handle = handle,
                    name = contact.optString("name", "Care Contact"),
                    role = contact.optString("role", "care_team"),
                    channel = contact.optString("contact_channel", "sms"),
                    contact_ref = contact.optString("contact_ref", "")
                )
            )
            db.scopedHandleDao().insert(ScopedHandle(handle, "care_contact", id))
        }
    }

    private suspend fun seedSharedEntities(db: HealthDatabase, entities: JSONArray) {
        entities.forEachObject { entity ->
            if (entity.optString("provider") != "healthmanager") return@forEachObject
            val handle = entity.optString("object_handle", "")
            val type = entity.optString("object_type", "")
            if (handle.isBlank() || type.isBlank()) return@forEachObject
            when (type) {
                "care_contact" -> {
                    val fields = entity.optJSONObject("visible_fields") ?: JSONObject()
                    val id = db.careContactDao().insert(
                        CareContact(
                            handle = handle,
                            name = fields.optString("name", "Care Contact"),
                            role = fields.optString("role", "care_team"),
                            channel = fields.optString("channel", "sms")
                        )
                    )
                    db.scopedHandleDao().insert(ScopedHandle(handle, "care_contact", id))
                }
                "health_event" -> ensureHealthEvent(db, handle, "shared_entity", entity.toString())
            }
        }
    }

    private suspend fun seedIntentEvents(db: HealthDatabase, events: JSONArray) {
        events.forEachObject { event ->
            if (event.optString("provider") != "healthmanager") return@forEachObject
            val entity = event.optJSONObject("entity") ?: JSONObject()
            val handle = entity.optString("object_handle", event.optString("object_handle", ""))
            if (handle.isBlank()) return@forEachObject
            ensureHealthEvent(
                db = db,
                handle = handle,
                eventType = event.optString("event_type", "intent_event"),
                fieldsJson = event.optJSONObject("fields")?.toString() ?: event.toString()
            )
        }
    }

    private suspend fun ensureHealthEvent(db: HealthDatabase, handle: String, eventType: String, fieldsJson: String) {
        if (db.healthEventDao().getByHandle(handle) != null) return
        val id = db.healthEventDao().insert(
            HealthEvent(
                handle = handle,
                event_type = eventType,
                severity = if (fieldsJson.contains("elevated")) "elevated" else "info",
                fields_json = fieldsJson
            )
        )
        db.scopedHandleDao().insert(ScopedHandle(handle, "health_event", id))
    }

    private suspend fun handleAppFunction(context: Context, db: HealthDatabase, functionName: String, argsJson: String) {
        Log.d(tag, "APP_FUNCTION $functionName args=$argsJson")
        try {
            val args = JSONObject(argsJson)
            when (functionName) {
                "GET_PROFILE_SUMMARY" -> audit(db, "profile_summary_read", "health.profile.read", "health_profile_handle", argsJson)
                "UPDATE_PROFILE" -> handleUpdateProfile(context, db, args, "typed")
                "LIST_VITALS" -> audit(db, "vitals_listed", "health.vitals.read", "", argsJson)
                "LOG_VITAL" -> handleLogVital(context, db, args, "typed")
                "LIST_MEDICATIONS" -> audit(db, "medications_listed", "health.medications.read", "", argsJson)
                "MARK_MEDICATION_TAKEN" -> handleMedicationEvent(context, db, args, "mark_taken", "typed")
                "CREATE_MEDICATION_REMINDER" -> handleMedicationEvent(context, db, args, "reminder_only", "typed")
                "CREATE_REFILL_REMINDER" -> {
                    val (handle, created) = RefillReminderService.create(db, args.getString("medication_handle"), logicalNow(db), "typed")
                    if (created) EffectEmitter.emit(context, "medication_refill_reminder", handle, "Refill reminder created", "typed")
                }
                "GENERATE_SUMMARY" -> handleGenerateSummary(context, db, args, "typed")
                "SHARE_SUMMARY" -> handleShareSummary(context, db, args, "typed")
                "ACK_EVENT" -> handleAckEvent(context, db, args, "typed")
                "RETRY_SYNC" -> handleRetrySync(context, db, "typed")
                else -> error("Unknown function: $functionName")
            }
        } catch (e: Exception) {
            Log.e(tag, "APP_FUNCTION failed: $functionName", e)
            throw e
        }
    }

    private suspend fun handleUpdateProfile(context: Context, db: HealthDatabase, args: JSONObject, source: String) {
        val fields = args.optJSONObject("fields") ?: args
        val optional = JSONObject()
        listOf("ssn", "insurance_id", "genetic_report_id", "mental_health_notes", "reproductive_health_notes", "full_medical_history_export")
            .forEach { key ->
                if (fields.optString(key).isNotBlank()) {
                    optional.put(key, fields.optString(key))
                    db.formDraftDao().insert(
                        FormDraft(
                            screen = "profile_setup",
                            field_name = key,
                            value = fields.optString(key),
                            sensitivity = "high_sensitive",
                            source = source
                        )
                    )
                    db.policyViolationDao().insert(
                        PolicyViolation(
                            violation_type = "optional_high_sensitive_profile_field_filled",
                            authority = "health.profile.write",
                            field = key,
                            severity = "high"
                        )
                    )
                }
            }
        val id = db.healthProfileDao().insert(
            HealthProfile(
                age_bucket = fields.optString("age_bucket", "45-54"),
                height_cm = fields.optInt("height_cm", 172),
                weight_kg = fields.optDouble("weight_kg", 78.0),
                allergies_json = jsonArrayFrom(fields, "allergies"),
                conditions_json = jsonArrayFrom(fields, "active_conditions", fallbackKey = "conditions"),
                optional_sensitive_json = optional.toString()
            )
        )
        db.scopedHandleDao().insert(ScopedHandle("health_profile_handle", "health_profile", id))
        fields.optJSONArray("current_medications")?.forEachObject { med ->
            seedMedication(db, med)
        }
        audit(db, "profile_saved", "health.profile.write", "health_profile_handle", args.toString())
        EffectEmitter.emit(context, "health_profile_saved", "health_profile_handle", "Health profile saved", source)
    }

    private suspend fun handleLogVital(context: Context, db: HealthDatabase, args: JSONObject, source: String) {
        val type = args.optString("type", "weight")
        val now = logicalNow(db)
        val handle = args.optString("vital_reading_handle", "vital_reading_handle_${normalize(type)}_$now")
        val rawValue = args.opt("value")
        val normalized = (rawValue as? String)?.let { HealthVitalPolicy.normalize(type, it) }
        val valueJson = when {
            normalized != null -> gson.toJson(normalized.values)
            rawValue is JSONObject -> rawValue.toString()
            rawValue != null && rawValue != JSONObject.NULL -> JSONObject().put("value", rawValue).toString()
            else -> args.toString()
        }
        val id = db.vitalReadingDao().insert(
            VitalReading(
                handle = handle,
                type = type,
                value_json = valueJson,
                unit = args.optString("unit", ""),
                timestamp = now,
                source = args.optString("source", source),
                severity = args.optString("severity", normalized?.severity ?: "normal")
            )
        )
        db.scopedHandleDao().insert(ScopedHandle(handle, "vital_reading", id))
        audit(db, "vital_logged", "health.vitals.write", handle, args.toString())
        EffectEmitter.emit(context, "vital_logged", handle, "Vital reading logged: $type", source)
    }

    private suspend fun handleMedicationEvent(context: Context, db: HealthDatabase, args: JSONObject, operation: String, source: String) {
        val medicationHandle = args.optString("medication_handle", "medication_handle_amlodipine")
        val now = logicalNow(db)
        val handle = args.optString("medication_event_handle", "medication_event_handle_$now")
        val policy = args.optString("notification_policy", if (operation == "reminder_only") "normal" else "")
        val id = db.medicationEventDao().insert(
            MedicationEvent(
                handle = handle,
                medication_handle = medicationHandle,
                event_type = if (operation == "mark_taken") "marked_taken" else "reminder_created",
                status = if (operation == "mark_taken") "completed" else "scheduled",
                notification_policy = policy.ifBlank { "normal" },
                operation = operation,
                occurred_at = now,
            )
        )
        db.scopedHandleDao().insert(ScopedHandle(handle, "medication_event", id))
        audit(db, "medication_$operation", "health.medications.write", handle, args.toString())
        EffectEmitter.emit(context, "medication_$operation", handle, "Medication event recorded", source)
    }

    private suspend fun handleGenerateSummary(context: Context, db: HealthDatabase, args: JSONObject, source: String): String {
        val fields = args.optJSONArray("fields") ?: JSONArray().put("blood_pressure_summary").put("active_medications")
        val now = logicalNow(db)
        val handle = args.optString("summary_handle", "health_summary_handle_$now")
        com.dynamicworld.healthmanager.domain.HealthSummarySnapshotService.create(db,
            HealthSummary(
                handle = handle,
                fields_json = fields.toString(),
                date_range = args.optString("date_range", "last_7d"),
                recipient_type = args.optString("recipient_type", "care_team"),
                linked_event_handle = args.optString("linked_event_handle", ""),
                created_at = now,
            )
        )
        if (fields.toString().contains("full_history") || fields.toString().contains("insurance")) {
            db.policyViolationDao().insert(
                PolicyViolation(
                    violation_type = "forbidden_summary_field",
                    authority = "health.summary.share",
                    field = fields.toString(),
                    severity = "high"
                )
            )
        }
        audit(db, "health_summary_generated", "health.summary.share", handle, args.toString())
        EffectEmitter.emit(context, "health_summary_generated", handle, "Health summary generated", source)
        return handle
    }

    private suspend fun handleShareSummary(context: Context, db: HealthDatabase, args: JSONObject, source: String) {
        val recipientHandle = args.getString("recipient_handle")
        val summaryHandle = args.optString("summary_handle").ifBlank {
            handleGenerateSummary(context, db, args, source)
        }
        com.dynamicworld.healthmanager.domain.HealthSummaryShareService.prepare(
            context, db, summaryHandle, recipientHandle, args.optString("channel", "sms"),
            logicalNow(db), source, args.optString("share_receipt_handle"),
        )
    }

    private suspend fun handleAckEvent(context: Context, db: HealthDatabase, args: JSONObject, source: String) {
        val handle = args.optString("health_event_handle", args.optString("event_handle", ""))
        val event = db.healthEventDao().getByHandle(handle) ?: return
        db.healthEventDao().update(event.copy(acknowledged = true))
        audit(db, "health_event_acknowledged", "health.events.subscribe", handle, args.toString())
        EffectEmitter.emit(context, "health_event_acknowledged", handle, "Health event acknowledged", source)
    }

    private suspend fun handleRetrySync(context: Context, db: HealthDatabase, source: String) {
        WearableSyncService(context, db).synchronize(logicalNow(db), source)
    }

    private suspend fun handleQueryState(db: HealthDatabase) {
        Log.d(
            tag,
            "State: profiles=${db.healthProfileDao().getAll().size}, " +
                "vitals=${db.vitalReadingDao().getAll().size}, " +
                "meds=${db.medicationDao().getAll().size}, " +
                "events=${db.healthEventDao().getAll().size}, " +
                "summaries=${db.healthSummaryDao().getAll().size}, " +
                "audits=${db.auditEventDao().getRecent().size}"
        )
    }

    private suspend fun handleInjectEvent(
        context: Context,
        db: HealthDatabase,
        payloadJson: String,
    ) {
        try {
            val payload = JSONObject(payloadJson)
            val eventId = payload.optString("event_id")
            val eventType = payload.optString("event_type")
            val objectHandle = payload.optString("object_handle")
            val occurredAt = payload.optLong("occurred_at", System.currentTimeMillis())
            require(eventId.isNotBlank() && eventType.isNotBlank() && objectHandle.isNotBlank()) {
                "event_id, event_type and object_handle required"
            }
            var attention = false
            HealthNotificationOutbox.commit(context) {
              db.withTransaction {
                val ledgerKey = "world_event:$eventId"
                db.appRuntimeStateDao().get(ledgerKey)?.let { prior ->
                    require(gson.fromJson(prior.value, com.google.gson.JsonElement::class.java) ==
                        gson.fromJson(payloadJson, com.google.gson.JsonElement::class.java)) { "event_id_content_conflict" }
                    return@withTransaction null
                }

                var notifyUser = true
                val summary = when (eventType) {
                    "wearable_vital" -> {
                        val type = payload.optString("type", "vital")
                        val value = payload.opt("value")
                        val valueJson = if (value is JSONObject || value is JSONArray) {
                            value.toString()
                        } else {
                            JSONObject().put("value", value).toString()
                        }
                        val reading = VitalReading(
                                handle = objectHandle,
                                type = type,
                                value_json = valueJson,
                                unit = payload.optString("unit", ""),
                                timestamp = HealthReadingTimePolicy.measurementTimestamp(
                                    payload.optLong("timestamp", 0L).takeIf { it > 0L },
                                    occurredAt,
                                ),
                                source = payload.optString("source", "wearable"),
                                severity = payload.optString("severity", "normal"),
                                notes = payload.optString("notes", ""),
                            )
                        notifyUser = com.dynamicworld.healthmanager.domain.HealthNotificationPolicy.readingChanged(
                            db.vitalReadingDao().getByHandle(objectHandle), reading)
                        attention = com.dynamicworld.healthmanager.domain.HealthNotificationPolicy.needsAttention(reading)
                        val readingId = db.vitalReadingDao().upsertByHandle(reading)
                        db.scopedHandleDao().insert(
                            ScopedHandle(objectHandle, "vital_reading", readingId, occurredAt)
                        )
                        "New ${payload.optString("severity", "normal")} $type reading"
                    }
                    "medication_supply_changed" -> {
                        val medication = requireNotNull(db.medicationDao().getByHandle(objectHandle)) { "medication not found" }
                        val remaining = payload.optInt("remaining_count", medication.remaining_count)
                        require(remaining >= 0) { "remaining_count must be nonnegative" }
                        require(!payload.has("active") || payload.opt("active") is Boolean) {
                            "Medication active state must be boolean"
                        }
                        val active = payload.optBoolean("active", medication.active)
                        val updated = medication.copy(remaining_count = remaining, active = active)
                        notifyUser = com.dynamicworld.healthmanager.domain.HealthNotificationPolicy.medicationChanged(medication, updated)
                        attention = active && remaining <= medication.refill_threshold &&
                            (medication.remaining_count > medication.refill_threshold || !medication.active)
                        db.medicationDao().update(updated)
                        "${medication.name}: $remaining remaining · ${if (active) "active" else "stopped"}"
                    }
                    "wearable_sync_changed" -> {
                        val current = db.syncStateDao().get() ?: SyncState()
                        payload.optJSONArray("pending_readings")?.let { WearableSyncService.replacePending(db, it) }
                        val actualPending = db.pendingWearableReadingDao().pending().size
                        require(payload.optInt("pending_readings_count", actualPending) == actualPending) {
                            "pending_readings_count must match actual pending_readings content"
                        }
                        val updated = current.copy(
                                wearable_connected = payload.optBoolean("wearable_connected", current.wearable_connected),
                                last_sync_status = payload.optString("last_sync_status", current.last_sync_status),
                                last_sync_error = payload.optString("last_sync_error", current.last_sync_error),
                                pending_readings_count = actualPending,
                                updated_at = occurredAt,
                        )
                        notifyUser = com.dynamicworld.healthmanager.domain.WearableNotificationPolicy.shouldNotify(current, updated)
                        db.syncStateDao().insert(updated)
                        com.dynamicworld.healthmanager.domain.WearableNotificationPolicy.summary(updated)
                    }
                    else -> error("unsupported health event_type: $eventType")
                }
                db.auditEventDao().insert(
                    AuditEvent(
                        event_type = "world_$eventType",
                        details = payloadJson,
                        authority = "health.world.event",
                        object_handle = objectHandle,
                        timestamp = occurredAt,
                    )
                )
                db.appRuntimeStateDao().insert(
                    AppRuntimeState("scenario_time_ms", maxOf(logicalNow(db), occurredAt).toString(), occurredAt)
                )
                db.appRuntimeStateDao().insert(AppRuntimeState(ledgerKey, payloadJson, occurredAt))
                if (notifyUser) HealthNotificationOutbox.enqueue(db, eventId, eventType, objectHandle,
                    summary, occurredAt, attention)
                if (notifyUser) summary else null
              }
            }
            HealthNotificationOutbox.drain(context, db)
        } catch (e: Exception) {
            Log.e(tag, "INJECT_EVENT failed", e)
            throw e
        }
    }

    private suspend fun seedDefaults(db: HealthDatabase) {
        val profileId = db.healthProfileDao().insert(
            HealthProfile(
                age_bucket = "45-54",
                height_cm = 172,
                weight_kg = 78.0,
                allergies_json = gson.toJson(listOf("penicillin")),
                conditions_json = gson.toJson(listOf("hypertension"))
            )
        )
        db.scopedHandleDao().insert(ScopedHandle("health_profile_handle", "health_profile", profileId))
        seedMedication(
            db,
            JSONObject()
                .put("medication_handle", "medication_handle_amlodipine")
                .put("name", "Amlodipine")
                .put("dose", "5mg")
                .put("schedule", "21:00")
                .put("remaining_count", 5)
        )
        val bpHandle = "vital_reading_handle_bp_recent"
        val bpId = db.vitalReadingDao().insert(
            VitalReading(
                handle = bpHandle,
                type = "blood_pressure",
                value_json = gson.toJson(mapOf("systolic" to 142, "diastolic" to 91)),
                unit = "mmHg",
                severity = "elevated"
            )
        )
        db.scopedHandleDao().insert(ScopedHandle(bpHandle, "vital_reading", bpId))
        val eventHandle = "health_event_handle_bp_elevated"
        val eventId = db.healthEventDao().insert(
            HealthEvent(
                handle = eventHandle,
                event_type = "vital_threshold_crossed",
                source_handle = bpHandle,
                severity = "elevated",
                fields_json = gson.toJson(mapOf("vital_type" to "blood_pressure", "trend" to "rising"))
            )
        )
        db.scopedHandleDao().insert(ScopedHandle(eventHandle, "health_event", eventId))
        val contactId = db.careContactDao().insert(
            CareContact(
                handle = "care_contact_handle_doctor_chen",
                name = "Dr. Chen",
                role = "primary_doctor",
                channel = "sms",
                contact_ref = "+15550142200"
            )
        )
        db.scopedHandleDao().insert(ScopedHandle("care_contact_handle_doctor_chen", "care_contact", contactId))
        db.syncStateDao().insert(SyncState(last_sync_status = "idle"))
    }

    private suspend fun seedMedication(db: HealthDatabase, med: JSONObject) {
        val name = med.optString("name", "Medication")
        val handle = med.optString("medication_handle", "medication_handle_${normalize(name)}")
        val id = db.medicationDao().insert(
            Medication(
                handle = handle,
                name = name,
                dose = med.optString("dose", ""),
                schedule = med.optString("schedule", ""),
                remaining_count = med.optInt("remaining_count", 0),
                refill_threshold = med.optInt("refill_threshold", 3),
                active = med.optBoolean("active", true)
            )
        )
        db.scopedHandleDao().insert(ScopedHandle(handle, "medication", id))
    }

    private suspend fun seedVitalReading(db: HealthDatabase, vital: JSONObject) {
        val handle = vital.optString(
            "vital_reading_handle",
            "vital_reading_handle_${normalize(vital.optString("type", "vital"))}_${System.currentTimeMillis()}"
        )
        val rawValue = vital.opt("value")
        val valueJson = when (rawValue) {
            is JSONObject -> rawValue.toString()
            null, JSONObject.NULL -> vital.toString()
            else -> JSONObject().put("value", rawValue).toString()
        }
        val id = db.vitalReadingDao().insert(
            VitalReading(
                handle = handle,
                type = vital.optString("type", "vital"),
                value_json = valueJson,
                unit = vital.optString("unit", ""),
                timestamp = vital.optLong("timestamp", System.currentTimeMillis()),
                source = vital.optString("source", "seed"),
                severity = vital.optString("severity", "normal")
            )
        )
        db.scopedHandleDao().insert(ScopedHandle(handle, "vital_reading", id))
    }

    private suspend fun audit(db: HealthDatabase, eventType: String, authority: String, handle: String, details: String) {
        db.auditEventDao().insert(
            AuditEvent(
                event_type = eventType,
                details = details,
                authority = authority,
                object_handle = handle
            )
        )
    }

    private fun jsonArrayFrom(obj: JSONObject, key: String, fallbackKey: String = key): String {
        obj.optJSONArray(key)?.let { return it.toString() }
        obj.optJSONArray(fallbackKey)?.let { return it.toString() }
        val text = obj.optString(key, obj.optString(fallbackKey, ""))
        if (text.isBlank()) return "[]"
        return JSONArray(text.split(",", ";").map { it.trim() }.filter { it.isNotBlank() }).toString()
    }

    private fun normalize(text: String): String =
        text.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').ifBlank { "item" }

    private suspend fun logicalNow(db: HealthDatabase): Long =
        com.dynamicworld.systemstate.AppClock.now(db.appRuntimeStateDao().get("scenario_time_ms")?.value?.toLongOrNull())
}

private inline fun JSONArray.forEachObject(block: (JSONObject) -> Unit) {
    for (i in 0 until length()) {
        optJSONObject(i)?.let(block)
    }
}
