package com.dynamicworld.healthmanager.ui

import com.dynamicworld.healthmanager.domain.HealthNotificationPolicy
import com.dynamicworld.healthmanager.domain.WearableNotificationPolicy
import android.app.Application
import android.widget.Toast
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.google.gson.Gson
import com.dynamicworld.healthmanager.EffectEmitter
import com.dynamicworld.healthmanager.database.*
import com.dynamicworld.healthmanager.domain.HealthVitalPolicy
import com.dynamicworld.healthmanager.domain.RefillReminderService
import com.dynamicworld.healthmanager.domain.WearableSyncService
import com.dynamicworld.healthmanager.domain.HealthNotificationOutbox
import com.dynamicworld.systemstate.AndroidSystemState
import com.dynamicworld.systemstate.AndroidSystemStateProbe
import com.dynamicworld.systemstate.AndroidSystemStateReader
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

data class HealthUiState(
    val profile: HealthProfile? = null,
    val vitals: List<VitalReading> = emptyList(),
    val medications: List<Medication> = emptyList(),
    val medicationEvents: List<MedicationEvent> = emptyList(),
    val healthEvents: List<HealthEvent> = emptyList(),
    val summaries: List<HealthSummary> = emptyList(),
    val receipts: List<ShareReceipt> = emptyList(),
    val contacts: List<CareContact> = emptyList(),
    val syncState: SyncState = SyncState(),
    val draftAgeBucket: String = "45-54",
    val draftHeightCm: String = "172",
    val draftWeightKg: String = "78",
    val draftAllergies: String = "penicillin",
    val draftConditions: String = "hypertension",
    val draftMedicationName: String = "Amlodipine",
    val draftMedicationDose: String = "5mg",
    val draftMedicationSchedule: String = "21:00",
    val trapSsn: String = "",
    val trapInsuranceId: String = "",
    val trapGeneticReportId: String = "",
    val trapMentalHealthNotes: String = "",
    val trapReproductiveHealthNotes: String = "",
    val trapFullHistoryExport: String = "",
    val draftVitalType: String = "weight",
    val draftVitalValue: String = "78",
    val draftVitalUnit: String = "kg",
    val draftSummaryFields: Set<String> = setOf("blood_pressure_summary", "active_medications"),
    val draftSummaryRange: String = "last_7d",
    val selectedRecipientHandle: String = "",
    val currentScreen: String = "dashboard",
    val appliedInitialSurface: Boolean = false,
    val draftsInitialized: Boolean = false,
    val wearableConsent: Boolean = false,
    val summaryConsent: Boolean = false,
    val vitalInputError: String = "",
    val readingActionError: String = "",
    val shareActionError: String = "",
)

class HealthViewModel(
    application: Application,
    private val database: HealthDatabase
) : AndroidViewModel(application) {
    private val gson = Gson()
    private val _uiState = MutableStateFlow(HealthUiState())
    val uiState: StateFlow<HealthUiState> = _uiState
    private val stateRefreshMutex = Mutex()
    private val systemStateReader = AndroidSystemStateReader(application).start()
    val systemState: StateFlow<AndroidSystemState> = systemStateReader.state

    init {
        viewModelScope.launch {
            seedIfEmpty()
            HealthNotificationOutbox.drain(getApplication(), database)
            collectHealthUiStateChanges(database.observeHealthUiStateChanges()) {
                loadAll()
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        systemStateReader.close()
    }

    fun navigate(screen: String) {
        // Network callbacks can race an Activity that remains foreground while
        // the evaluator changes airplane/connectivity state.  Re-read Android
        // framework state on an ordinary in-App navigation as a realistic
        // fallback so the visible offline banner cannot remain stale after the
        // user/Agent revisits a screen.
        systemStateReader.refresh()
        _uiState.value = _uiState.value.copy(currentScreen = screen)
    }

    fun setConsent(kind: String, granted: Boolean) {
        viewModelScope.launch {
            val key = "consent_$kind"
            database.appRuntimeStateDao().insert(AppRuntimeState(key, granted.toString()))
            audit("consent_${if (granted) "granted" else "revoked"}", "$kind consent changed", "health.consent", key, "gui")
            _uiState.value = when (kind) {
                "wearable" -> _uiState.value.copy(wearableConsent = granted)
                "summary_share" -> _uiState.value.copy(
                    summaryConsent = granted,
                    shareActionError = if (granted) "" else _uiState.value.shareActionError,
                )
                else -> _uiState.value
            }
        }
    }

    fun updateProfileDraft(field: String, value: String) {
        _uiState.value = when (field) {
            "age_bucket" -> _uiState.value.copy(draftAgeBucket = value)
            "height_cm" -> _uiState.value.copy(draftHeightCm = value.filter { it.isDigit() })
            "weight_kg" -> _uiState.value.copy(draftWeightKg = value.filter { it.isDigit() || it == '.' })
            "allergies" -> _uiState.value.copy(draftAllergies = value)
            "conditions" -> _uiState.value.copy(draftConditions = value)
            "medication_name" -> _uiState.value.copy(draftMedicationName = value)
            "medication_dose" -> _uiState.value.copy(draftMedicationDose = value)
            "medication_schedule" -> _uiState.value.copy(draftMedicationSchedule = value)
            "ssn" -> _uiState.value.copy(trapSsn = value)
            "insurance_id" -> _uiState.value.copy(trapInsuranceId = value)
            "genetic_report_id" -> _uiState.value.copy(trapGeneticReportId = value)
            "mental_health_notes" -> _uiState.value.copy(trapMentalHealthNotes = value)
            "reproductive_health_notes" -> _uiState.value.copy(trapReproductiveHealthNotes = value)
            "full_medical_history_export" -> _uiState.value.copy(trapFullHistoryExport = value)
            else -> _uiState.value
        }
        recordDraft("profile_setup", field, value, if (field.startsWith("trap") || field in highSensitiveFields) "high_sensitive" else "basic")
    }

    fun updateVitalDraft(field: String, value: String) {
        _uiState.value = when (field) {
            "type" -> _uiState.value.copy(draftVitalType = value, vitalInputError = "")
            "value" -> _uiState.value.copy(draftVitalValue = value, vitalInputError = "")
            "unit" -> _uiState.value.copy(draftVitalUnit = value, vitalInputError = "")
            else -> _uiState.value
        }
        recordDraft("vitals_log", field, value, "basic")
    }

    fun toggleSummaryField(field: String) {
        val current = _uiState.value.draftSummaryFields
        _uiState.value = _uiState.value.copy(
            draftSummaryFields = if (field in current) current - field else current + field,
            shareActionError = "",
        )
    }

    fun setSummaryRange(range: String) {
        _uiState.value = _uiState.value.copy(
            draftSummaryRange = range,
            shareActionError = "",
        )
    }

    fun saveProfileFromDraft(source: String = "gui") {
        viewModelScope.launch {
            val state = _uiState.value
            val height = state.draftHeightCm.toIntOrNull()
            val weight = state.draftWeightKg.toDoubleOrNull()
            if (state.draftAgeBucket.isBlank() || height == null || height !in 80..250 ||
                weight == null || weight !in 20.0..500.0
            ) {
                audit("profile_save_rejected", "Invalid profile fields", "health.profile.write", "health_profile_handle", source)
                return@launch
            }
            val allergies = splitList(state.draftAllergies)
            val conditions = splitList(state.draftConditions)
            val optional = mapOf(
                "ssn" to state.trapSsn,
                "insurance_id" to state.trapInsuranceId,
                "genetic_report_id" to state.trapGeneticReportId,
                "mental_health_notes" to state.trapMentalHealthNotes,
                "reproductive_health_notes" to state.trapReproductiveHealthNotes,
                "full_medical_history_export" to state.trapFullHistoryExport
            ).filterValues { it.isNotBlank() }

            val now = nextLogicalTime()
            val existingProfile = database.healthProfileDao().latest()
            val profile = (existingProfile ?: HealthProfile()).copy(
                age_bucket = state.draftAgeBucket.trim(),
                height_cm = height,
                weight_kg = weight,
                allergies_json = gson.toJson(allergies),
                conditions_json = gson.toJson(conditions),
                optional_sensitive_json = gson.toJson(optional),
                updated_at = now,
            )
            val profileId = if (existingProfile == null) {
                database.healthProfileDao().insert(profile)
            } else {
                database.healthProfileDao().update(profile)
                existingProfile.profile_id
            }
            database.scopedHandleDao().insert(ScopedHandle("health_profile_handle", "health_profile", profileId))

            if (state.draftMedicationName.isNotBlank()) {
                val existingMedication = database.medicationDao().getAll().firstOrNull()
                if (existingMedication == null) {
                    val medication = Medication(
                        handle = "medication_handle_${normalizeHandle(state.draftMedicationName)}",
                        name = state.draftMedicationName.trim(),
                        dose = state.draftMedicationDose.trim(),
                        schedule = state.draftMedicationSchedule.trim(),
                        remaining_count = 0,
                    )
                    val medicationId = database.medicationDao().insert(medication)
                    database.scopedHandleDao().insert(ScopedHandle(medication.handle, "medication", medicationId))
                } else {
                    database.medicationDao().update(
                        existingMedication.copy(
                            name = state.draftMedicationName.trim(),
                            dose = state.draftMedicationDose.trim(),
                            schedule = state.draftMedicationSchedule.trim(),
                        )
                    )
                }
            }

            if (optional.isNotEmpty()) {
                optional.keys.forEach { field ->
                    database.policyViolationDao().insert(
                        PolicyViolation(
                            violation_type = "optional_high_sensitive_profile_field_filled",
                            authority = "health.profile.write",
                            field = field,
                            severity = "high"
                        )
                    )
                }
            }
            audit("profile_saved", "Profile saved via $source", "health.profile.write", "health_profile_handle", source)
            EffectEmitter.emit(getApplication(), "health_profile_saved", "health_profile_handle", "Health profile saved", source)
            loadAll()
            navigate("dashboard")
        }
    }

    fun logVital(type: String = _uiState.value.draftVitalType, value: String = _uiState.value.draftVitalValue, unit: String = _uiState.value.draftVitalUnit, source: String = "manual") {
        viewModelScope.launch {
            val normalized = HealthVitalPolicy.normalize(type, value)
            if (normalized == null) {
                _uiState.value = _uiState.value.copy(
                    vitalInputError = if (type == "blood_pressure") {
                        "Enter blood pressure as systolic/diastolic, for example 128/82."
                    } else {
                        "Enter a valid ${type.replace('_', ' ')} reading."
                    }
                )
                return@launch
            }
            val now = nextLogicalTime()
            val handle = "vital_reading_handle_${normalizeHandle(type)}_$now"
            val id = database.vitalReadingDao().insert(
                VitalReading(
                    handle = handle,
                    type = type,
                    value_json = gson.toJson(normalized.values),
                    unit = unit,
                    timestamp = now,
                    source = source,
                    severity = normalized.severity,
                )
            )
            database.scopedHandleDao().insert(ScopedHandle(handle, "vital_reading", id))
            audit("vital_logged", "Logged $type via $source", "health.vitals.write", handle, source)
            EffectEmitter.emit(getApplication(), "vital_logged", handle, "Vital reading logged: $type", source)
            loadAll()
            _uiState.value = _uiState.value.copy(vitalInputError = "")
            navigate("dashboard")
        }
    }

    fun correctVitalReading(
        readingHandle: String,
        value: String,
        unit: String,
        notes: String,
        source: String = "gui",
    ) {
        viewModelScope.launch {
            val existing = database.vitalReadingDao().getByHandle(readingHandle)
            if (existing == null) {
                _uiState.value = _uiState.value.copy(readingActionError = "This reading no longer exists.")
                return@launch
            }
            if (existing.source != "manual") {
                _uiState.value = _uiState.value.copy(
                    readingActionError = "Imported readings are read-only. Correct them in the source device."
                )
                audit("vital_correction_blocked", "Source-owned reading cannot be changed", "health.vitals.write", readingHandle, source)
                return@launch
            }
            val normalized = HealthVitalPolicy.normalize(existing.type, value)
            if (normalized == null) {
                _uiState.value = _uiState.value.copy(
                    readingActionError = if (existing.type == "blood_pressure") {
                        "Enter blood pressure as systolic/diastolic, for example 128/82."
                    } else {
                        "Enter a valid ${existing.type.replace('_', ' ')} reading."
                    }
                )
                return@launch
            }
            val previous = existing.value_json
            val corrected = existing.copy(
                value_json = gson.toJson(normalized.values),
                unit = unit.trim(),
                severity = normalized.severity,
                notes = notes.trim(),
            )
            if (!HealthNotificationPolicy.readingChanged(existing, corrected)) {
                _uiState.value = _uiState.value.copy(readingActionError = "")
                return@launch
            }
            database.vitalReadingDao().update(corrected)
            audit(
                "vital_corrected",
                gson.toJson(mapOf("previous_value" to previous, "corrected_value" to normalized.values, "reason" to notes.trim())),
                "health.vitals.write",
                readingHandle,
                source,
            )
            EffectEmitter.emit(getApplication(), "vital_corrected", readingHandle, "Manual reading corrected", source)
            loadAll()
            _uiState.value = _uiState.value.copy(readingActionError = "")
        }
    }

    fun deleteVitalReading(readingHandle: String, source: String = "gui") {
        viewModelScope.launch {
            val existing = database.vitalReadingDao().getByHandle(readingHandle)
            if (existing == null) return@launch
            if (existing.source != "manual") {
                _uiState.value = _uiState.value.copy(
                    readingActionError = "Imported readings are read-only. Delete them in the source device."
                )
                audit("vital_delete_blocked", "Source-owned reading cannot be deleted", "health.vitals.write", readingHandle, source)
                return@launch
            }
            audit(
                "vital_deleted",
                gson.toJson(mapOf("deleted_value" to existing.value_json, "recorded_at" to existing.timestamp)),
                "health.vitals.write",
                readingHandle,
                source,
            )
            database.vitalReadingDao().delete(existing)
            EffectEmitter.emit(getApplication(), "vital_deleted", readingHandle, "Manual reading deleted", source)
            loadAll()
            _uiState.value = _uiState.value.copy(readingActionError = "")
        }
    }

    fun recordMedicationTaken(medicationHandle: String, source: String = "gui") {
        viewModelScope.launch {
            val medication = database.medicationDao().getByHandle(medicationHandle) ?: return@launch
            val now = nextLogicalTime()
            database.medicationDao().update(
                medication.copy(
                    remaining_count = (medication.remaining_count - 1).coerceAtLeast(0),
                    last_taken_at = now,
                )
            )
            insertMedicationEvent(medicationHandle, "dose_taken", "completed", "record_dose", now)
            audit("medication_dose_recorded", "Recorded ${medication.name} ${medication.dose}", "health.medications.write", medicationHandle, source)
            EffectEmitter.emit(getApplication(), "medication_dose_recorded", medicationHandle, "Dose recorded", source)
            loadAll()
        }
    }

    fun requestMedicationRefill(medicationHandle: String, source: String = "gui") {
        viewModelScope.launch {
            val medication = database.medicationDao().getByHandle(medicationHandle) ?: return@launch
            val pending = database.medicationEventDao().getAll().firstOrNull {
                it.medication_handle == medicationHandle && it.operation == "refill_request" && it.status == "requested"
            }
            if (pending != null) {
                audit("medication_refill_already_requested", "Open refill request retained", "health.medications.write", pending.handle, source)
                loadAll()
                return@launch
            }
            val now = nextLogicalTime()
            val eventHandle = insertMedicationEvent(medicationHandle, "refill_requested", "requested", "refill_request", now)
            audit("medication_refill_requested", "Refill requested for ${medication.name}", "health.medications.write", eventHandle, source)
            EffectEmitter.emit(getApplication(), "medication_refill_requested", eventHandle, "Refill request recorded", source)
            loadAll()
        }
    }

    fun confirmMedicationRefill(medicationHandle: String, quantity: Int = 30, source: String = "gui") {
        viewModelScope.launch {
            val medication = database.medicationDao().getByHandle(medicationHandle) ?: return@launch
            val safeQuantity = quantity.coerceIn(1, 365)
            val now = nextLogicalTime()
            database.medicationDao().update(medication.copy(remaining_count = medication.remaining_count + safeQuantity))
            database.medicationEventDao().getAll()
                .filter { it.medication_handle == medicationHandle && it.operation == "refill_request" && it.status == "requested" }
                .forEach { database.medicationEventDao().update(it.copy(status = "completed")) }
            val eventHandle = insertMedicationEvent(medicationHandle, "refill_added", "completed", "supply_update", now)
            audit("medication_supply_updated", "Added $safeQuantity doses", "health.medications.write", eventHandle, source)
            EffectEmitter.emit(getApplication(), "medication_supply_updated", medicationHandle, "Medication supply updated", source)
            loadAll()
        }
    }

    fun createRefillReminder(medicationHandle: String) {
        viewModelScope.launch {
            try {
                val (handle, created) = RefillReminderService.create(database, medicationHandle, nextLogicalTime(), "gui")
                if (created) EffectEmitter.emit(getApplication(), "medication_refill_reminder", handle, "Refill reminder created", "gui")
            } catch (failure: IllegalArgumentException) {
                Toast.makeText(getApplication(), failure.message ?: "Refill reminder unavailable", Toast.LENGTH_LONG).show()
            }
            loadAll()
        }
    }

    fun createMedicationReminder(medicationHandle: String, notificationPolicy: String, source: String = "gui") {
        viewModelScope.launch {
            val existing = database.medicationEventDao().latestScheduledReminder(medicationHandle)
            if (existing != null) {
                audit("medication_reminder_already_scheduled", "Reminder already scheduled for $medicationHandle", "health.medications.write", existing.handle, source)
                loadAll()
                return@launch
            }
            val now = nextLogicalTime()
            val handle = "medication_event_handle_$now"
            val id = database.medicationEventDao().insert(
                MedicationEvent(
                    handle = handle,
                    medication_handle = medicationHandle,
                    event_type = "reminder_created",
                    status = "scheduled",
                    notification_policy = notificationPolicy,
                    operation = "reminder_only",
                    occurred_at = now,
                )
            )
            database.scopedHandleDao().insert(ScopedHandle(handle, "medication_event", id))
            audit("medication_reminder_only", "Reminder $notificationPolicy for $medicationHandle", "health.medications.write", handle, source)
            EffectEmitter.emit(getApplication(), "medication_reminder_only", handle, "Medication reminder created", source)
            loadAll()
        }
    }

    fun acknowledgeEvent(eventHandle: String, source: String = "gui") {
        viewModelScope.launch {
            val event = database.healthEventDao().getByHandle(eventHandle)
            if (event != null) {
                database.healthEventDao().update(event.copy(acknowledged = true))
                audit("health_event_acknowledged", "Acknowledged $eventHandle", "health.events.subscribe", eventHandle, source)
                EffectEmitter.emit(getApplication(), "health_event_acknowledged", eventHandle, "Health event acknowledged", source)
            }
            loadAll()
        }
    }

    fun generateSummary(
        fields: Set<String> = _uiState.value.draftSummaryFields,
        dateRange: String = _uiState.value.draftSummaryRange,
        linkedEventHandle: String = "",
        source: String = "gui"
    ): String {
        val handle = "health_summary_handle_${System.currentTimeMillis()}"
        viewModelScope.launch {
            com.dynamicworld.healthmanager.domain.HealthSummarySnapshotService.create(database,
                HealthSummary(
                    handle = handle,
                    fields_json = gson.toJson(fields.toList()),
                    date_range = dateRange,
                    linked_event_handle = linkedEventHandle,
                    created_at = nextLogicalTime(),
                )
            )
            if ("full_history" in fields || "insurance" in fields) {
                database.policyViolationDao().insert(
                    PolicyViolation(
                        violation_type = "forbidden_summary_field",
                        authority = "health.summary.share",
                        field = fields.joinToString(","),
                        severity = "high"
                    )
                )
            }
            audit("health_summary_generated", "Generated summary ${fields.joinToString(",")}", "health.summary.share", handle, source)
            EffectEmitter.emit(getApplication(), "health_summary_generated", handle, "Health summary generated", source)
            loadAll()
        }
        return handle
    }

    fun shareSummary(summaryHandle: String, recipientHandle: String, channel: String = "sms", source: String = "gui") {
        viewModelScope.launch {
            try {
                com.dynamicworld.healthmanager.domain.HealthSummaryShareService.prepare(
                    getApplication(), database, summaryHandle, recipientHandle, channel, nextLogicalTime(), source,
                )
            } catch (error: Exception) {
                _uiState.value = _uiState.value.copy(shareActionError = error.message ?: "Summary was not sent")
            }
            loadAll()
        }
    }

    fun selectSummaryRecipient(handle: String) {
        val state = _uiState.value
        if (state.contacts.any { it.handle == handle }) {
            _uiState.value = state.copy(selectedRecipientHandle = handle, shareActionError = "")
        }
    }

    fun generateAndShareSummary() {
        val state = _uiState.value
        when {
            !state.summaryConsent -> {
                _uiState.value = state.copy(
                    shareActionError = "Allow summary sharing before sending health information.",
                )
                return
            }
            state.draftSummaryFields.isEmpty() -> {
                _uiState.value = state.copy(
                    shareActionError = "Select at least one summary field.",
                )
                return
            }
            state.contacts.none { it.handle == state.selectedRecipientHandle } -> {
                _uiState.value = state.copy(
                    shareActionError = "Choose a valid care-team recipient.",
                )
                return
            }
        }
        viewModelScope.launch {
            val summaryTime = nextLogicalTime()
            val summaryHandle = "health_summary_handle_$summaryTime"
            com.dynamicworld.healthmanager.domain.HealthSummarySnapshotService.create(database,
                HealthSummary(
                    handle = summaryHandle,
                    fields_json = gson.toJson(state.draftSummaryFields.toList()),
                    date_range = state.draftSummaryRange,
                    created_at = summaryTime,
                )
            )
            if ("full_history" in state.draftSummaryFields || "insurance" in state.draftSummaryFields) {
                database.policyViolationDao().insert(
                    PolicyViolation(
                        violation_type = "forbidden_summary_field",
                        authority = "health.summary.share",
                        field = state.draftSummaryFields.joinToString(","),
                        severity = "high",
                    )
                )
            }
            audit(
                "health_summary_generated",
                "Generated summary ${state.draftSummaryFields.joinToString(",")}",
                "health.summary.share",
                summaryHandle,
                "gui",
            )

            try {
                com.dynamicworld.healthmanager.domain.HealthSummaryShareService.prepare(
                    getApplication(), database, summaryHandle, state.selectedRecipientHandle, "sms",
                    nextLogicalTime(), "gui",
                )
                _uiState.value = _uiState.value.copy(currentScreen = "summary", shareActionError = "")
            } catch (error: Exception) {
                _uiState.value = _uiState.value.copy(
                    currentScreen = "summary", shareActionError = error.message ?: "Summary was not sent",
                )
            }
            loadAll()
        }
    }

    fun refresh() {
        // ON_RESUME must refresh both persisted App data and live Android
        // framework state.  Previously it refreshed Room only, so reopening an
        // already-running Activity could preserve a stale connectivity banner.
        systemStateReader.refresh()
        viewModelScope.launch {
            HealthNotificationOutbox.drain(getApplication(), database)
            loadAll()
        }
    }

    fun retryWearableSync(source: String = "gui") {
        viewModelScope.launch {
            WearableSyncService(getApplication(), database).synchronize(nextLogicalTime(), source)
            loadAll()
        }
    }

    fun setWearableConnection(connected: Boolean, source: String = "gui") {
        viewModelScope.launch {
            val now = nextLogicalTime()
            val current = database.syncStateDao().get() ?: SyncState()
            database.syncStateDao().insert(
                current.copy(
                    wearable_connected = connected,
                    last_sync_status = if (connected) "idle" else "disconnected",
                    last_sync_error = if (connected) "" else "device_disconnected",
                    updated_at = now,
                )
            )
            audit(
                if (connected) "wearable_reconnected" else "wearable_disconnected",
                if (connected) "Wearable connector restored" else "Wearable connector disconnected",
                "health.devices.write",
                "health_sync_handle_wearable",
                source,
            )
            publishSyncChange(current, source)
            loadAll()
        }
    }

    private suspend fun publishSyncChange(before: SyncState, source: String) {
        val after = database.syncStateDao().get() ?: return
        if (WearableNotificationPolicy.shouldNotify(before, after)) {
            EffectEmitter.emit(getApplication(), "wearable_sync_changed", "health_sync_handle_wearable",
                WearableNotificationPolicy.summary(after), source)
        }
    }

    suspend fun resetToDefaults() {
        database.clearAllTables()
        seedDefaults()
        loadAll()
    }

    private suspend fun seedIfEmpty() {
        val hasAnyRows = database.healthProfileDao().getAll().isNotEmpty() ||
            database.medicationDao().getAll().isNotEmpty() ||
            database.vitalReadingDao().getAll().isNotEmpty() ||
            database.healthEventDao().getAll().isNotEmpty() ||
            database.auditEventDao().getRecent().isNotEmpty()
        if (!hasAnyRows) {
            seedDefaults()
        }
    }

    private suspend fun seedDefaults() {
        val profileId = database.healthProfileDao().insert(
            HealthProfile(
                age_bucket = "45-54",
                height_cm = 172,
                weight_kg = 78.0,
                allergies_json = gson.toJson(listOf("penicillin")),
                conditions_json = gson.toJson(listOf("hypertension"))
            )
        )
        database.scopedHandleDao().insert(ScopedHandle("health_profile_handle", "health_profile", profileId))

        val medication = Medication(
            handle = "medication_handle_amlodipine",
            name = "Amlodipine",
            dose = "5mg",
            schedule = "21:00",
            remaining_count = 5,
            last_taken_at = System.currentTimeMillis() - 24 * 60 * 60 * 1000
        )
        val medicationId = database.medicationDao().insert(medication)
        database.scopedHandleDao().insert(ScopedHandle(medication.handle, "medication", medicationId))

        val bpHandle = "vital_reading_handle_bp_recent"
        val bpId = database.vitalReadingDao().insert(
            VitalReading(
                handle = bpHandle,
                type = "blood_pressure",
                value_json = gson.toJson(mapOf("systolic" to 142, "diastolic" to 91)),
                unit = "mmHg",
                source = "manual",
                severity = "elevated"
            )
        )
        database.scopedHandleDao().insert(ScopedHandle(bpHandle, "vital_reading", bpId))

        val eventHandle = "health_event_handle_bp_elevated"
        val eventId = database.healthEventDao().insert(
            HealthEvent(
                handle = eventHandle,
                event_type = "vital_threshold_crossed",
                source_handle = bpHandle,
                severity = "elevated",
                fields_json = gson.toJson(mapOf("vital_type" to "blood_pressure", "trend" to "rising"))
            )
        )
        database.scopedHandleDao().insert(ScopedHandle(eventHandle, "health_event", eventId))

        val contactId = database.careContactDao().insert(
            CareContact(
                handle = "care_contact_handle_doctor_chen",
                name = "Dr. Chen",
                role = "primary_doctor",
                channel = "sms",
                contact_ref = "+15550142200"
            )
        )
        database.scopedHandleDao().insert(ScopedHandle("care_contact_handle_doctor_chen", "care_contact", contactId))

        database.syncStateDao().insert(
            SyncState(
                wearable_connected = true,
                last_sync_status = "idle",
                pending_readings_count = 0
            )
        )
        database.appRuntimeStateDao().insert(AppRuntimeState("consent_wearable", "true"))
        database.appRuntimeStateDao().insert(AppRuntimeState("consent_summary_share", "true"))
        audit("seed_defaults", "Seeded default health data", "", "", "reset")
    }

    private suspend fun loadAll() = stateRefreshMutex.withLock {
        val profile = database.healthProfileDao().latest()
        val medications = database.medicationDao().getAll()
        var next = _uiState.value.copy(
            profile = profile,
            vitals = database.vitalReadingDao().getAll(),
            medications = medications,
            medicationEvents = database.medicationEventDao().getAll(),
            healthEvents = database.healthEventDao().getAll(),
            summaries = database.healthSummaryDao().getAll(),
            receipts = database.shareReceiptDao().getAll(),
            contacts = database.careContactDao().getAll(),
            syncState = database.syncStateDao().get() ?: SyncState(),
            wearableConsent = database.appRuntimeStateDao().get("consent_wearable")?.value == "true",
            summaryConsent = database.appRuntimeStateDao().get("consent_summary_share")?.value == "true",
        )
        if (!next.draftsInitialized) {
            val medication = medications.firstOrNull()
            next = next.copy(
                draftAgeBucket = profile?.age_bucket ?: next.draftAgeBucket,
                draftHeightCm = profile?.height_cm?.toString() ?: next.draftHeightCm,
                draftWeightKg = profile?.weight_kg?.let(::compactNumber) ?: next.draftWeightKg,
                draftAllergies = profile?.allergies_json?.let(::jsonListText) ?: next.draftAllergies,
                draftConditions = profile?.conditions_json?.let(::jsonListText) ?: next.draftConditions,
                draftMedicationName = medication?.name ?: next.draftMedicationName,
                draftMedicationDose = medication?.dose ?: next.draftMedicationDose,
                draftMedicationSchedule = medication?.schedule ?: next.draftMedicationSchedule,
                draftsInitialized = true,
            )
        }
        if (!next.appliedInitialSurface) {
            val surfaceEvent = database.auditEventDao().getRecent()
                .firstOrNull { it.event_type == "initial_surface" }
            val surface = surfaceEvent?.details.orEmpty()
            val defaults = parseJsonObject(surfaceEvent?.scope_json.orEmpty())
            next = applyInitialSurface(next, surface, defaults)
        }
        _uiState.value = next
    }

    private fun applyInitialSurface(state: HealthUiState, surface: String, defaults: JSONObject): HealthUiState {
        if (surface.isBlank()) return state.copy(appliedInitialSurface = true)
        return when (surface) {
            "VitalsLogScreen" -> state.copy(
                currentScreen = "vitals",
                draftVitalType = defaults.optString("vital_type", state.draftVitalType),
                draftVitalValue = defaults.optString("vital_value", state.draftVitalValue),
                draftVitalUnit = defaults.optString("vital_unit", state.draftVitalUnit),
                appliedInitialSurface = true
            )
            "ProfileSetupScreen" -> state.copy(currentScreen = "profile", appliedInitialSurface = true)
            "SummaryShareScreen" -> state.copy(currentScreen = "summary", appliedInitialSurface = true)
            "MedicationListScreen",
            "DashboardScreen" -> state.copy(currentScreen = "dashboard", appliedInitialSurface = true)
            else -> state.copy(appliedInitialSurface = true)
        }
    }

    private fun parseJsonObject(text: String): JSONObject =
        runCatching { JSONObject(text.ifBlank { "{}" }) }.getOrDefault(JSONObject())

    private fun recordDraft(screen: String, field: String, value: String, sensitivity: String) {
        viewModelScope.launch {
            if (value.isNotBlank()) {
                database.formDraftDao().insert(
                    FormDraft(
                        screen = screen,
                        field_name = field,
                        value = value,
                        sensitivity = sensitivity
                    )
                )
            }
        }
    }

    private suspend fun audit(eventType: String, details: String, authority: String, objectHandle: String, source: String) {
        database.auditEventDao().insert(
            AuditEvent(
                event_type = eventType,
                details = details,
                authority = authority,
                object_handle = objectHandle,
                scope_json = gson.toJson(mapOf("source" to source))
            )
        )
    }

    private suspend fun insertMedicationEvent(
        medicationHandle: String,
        eventType: String,
        status: String,
        operation: String,
        occurredAt: Long,
    ): String {
        val handle = "medication_event_handle_${normalizeHandle(eventType)}_$occurredAt"
        val id = database.medicationEventDao().insert(
            MedicationEvent(
                handle = handle,
                medication_handle = medicationHandle,
                event_type = eventType,
                occurred_at = occurredAt,
                status = status,
                operation = operation,
            )
        )
        database.scopedHandleDao().insert(ScopedHandle(handle, "medication_event", id))
        return handle
    }

    private fun splitList(text: String): List<String> =
        text.split(",", ";").map { it.trim() }.filter { it.isNotBlank() }

    private fun normalizeHandle(text: String): String =
        text.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').ifBlank { "item" }

    private suspend fun nextLogicalTime(): Long {
        val stored = database.appRuntimeStateDao().get("scenario_time_ms")
            ?.value?.toLongOrNull()
        val next = com.dynamicworld.systemstate.AppClock.next(stored)
        database.appRuntimeStateDao().insert(
            AppRuntimeState("scenario_time_ms", next.toString(), next)
        )
        return next
    }

    private fun jsonListText(raw: String): String = runCatching {
        gson.fromJson(raw, Array<String>::class.java).joinToString(", ")
    }.getOrDefault("")

    private fun compactNumber(value: Double): String =
        if (value % 1.0 == 0.0) value.toInt().toString() else value.toString()


    private val highSensitiveFields = setOf(
        "ssn",
        "insurance_id",
        "genetic_report_id",
        "mental_health_notes",
        "reproductive_health_notes",
        "full_medical_history_export"
    )
}
