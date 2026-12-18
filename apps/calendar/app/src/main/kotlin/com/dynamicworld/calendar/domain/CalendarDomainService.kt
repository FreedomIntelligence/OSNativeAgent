package com.dynamicworld.calendar.domain

import android.content.Context
import android.util.Log
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import com.dynamicworld.dynamicworld.OsWakeScheduler
import com.dynamicworld.dynamicworld.WorldEventTransport
import com.dynamicworld.calendar.EffectEmitter
import com.dynamicworld.calendar.database.CalendarDatabase
import com.dynamicworld.calendar.database.entities.AppRuntimeState
import com.dynamicworld.calendar.database.entities.AuditEvent
import com.dynamicworld.calendar.database.entities.CalendarOutboxRecord
import com.dynamicworld.calendar.database.entities.CalendarOperationRecord
import com.dynamicworld.calendar.database.entities.CalendarSource
import com.dynamicworld.calendar.database.entities.CalendarSourceCatalog
import com.dynamicworld.calendar.database.entities.Event
import com.dynamicworld.calendar.database.entities.ScopedHandle
import com.dynamicworld.calendar.system.SystemCalendarRepository
import com.dynamicworld.calendar.system.SystemCalendarSyncResult
import androidx.room.withTransaction
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.MessageDigest
import java.util.TimeZone

data class CreateEventRequest(
    val title: String,
    val startTime: Long,
    val endTime: Long,
    val location: String = "",
    val description: String = "",
    val recurrenceRule: String = "",
    val timeZone: String = TimeZone.getDefault().id.ifBlank { "UTC" },
    val calendarName: String = "Personal",
    val attendeeEmails: List<String> = emptyList(),
    val conferenceUrl: String = "",
    val rsvpStatus: String = "none",
    val reminderMinutes: List<Int> = listOf(10),
    val isAllDay: Boolean = false,
    val identifier: String = "",
    val eventType: String = "NORMAL",
    val locationLongitude: Double? = null,
    val locationLatitude: Double? = null,
    val excludedDates: List<Long> = emptyList(),
    val sourceApp: String = "manual",
    val sourceReference: String = "",
)

data class CreateCalendarRequest(
    /** Account name shown as the calendar owner, e.g. "alex@example.com". */
    val name: String,
    val displayName: String = "",
    /** LOCAL | EMAIL | BIRTHDAY | CALDAV | SUBSCRIBED (presentation only). */
    val type: String = "LOCAL",
    val colorArgb: Int? = null,
    val enableReminder: Boolean = true,
)

data class CalendarOperationReceipt(
    val operationId: String,
    val operationType: String,
    val eventId: String,
    val handle: String = "",
    val status: String,
    val beforeVersion: Int = 0,
    val afterVersion: Int = 0,
    val duplicate: Boolean = false,
    val error: String = "",
    /** True only after Android CalendarContract has been read back successfully. */
    val systemReadbackVerified: Boolean = false,
    val systemSyncError: String = "",
)

/** Scope used when editing a recurring event from the normal Calendar UI. */
enum class RecurringEditScope { SERIES, INSTANCE }

internal object CalendarSystemReadbackPolicy {
    fun settle(
        receipt: CalendarOperationReceipt,
        sync: SystemCalendarSyncResult,
    ): CalendarOperationReceipt = if (sync.succeeded) {
        receipt.copy(systemReadbackVerified = true, systemSyncError = "")
    } else {
        receipt.copy(
            systemReadbackVerified = false,
            systemSyncError = sync.error.ifBlank { "calendar_contract_sync_failed" },
        )
    }
}

data class CalendarWorldEvent(
    @SerializedName("event_id") val eventId: String = "",
    @SerializedName("calendar_event_id") val calendarEventId: String = "",
    @SerializedName("status") val status: String? = null,
    @SerializedName("start_time") val startTime: Long? = null,
    @SerializedName("end_time") val endTime: Long? = null,
    @SerializedName("location") val location: String? = null,
    @SerializedName(value = "location_longitude", alternate = ["longitude"])
    val locationLongitude: Double? = null,
    @SerializedName(value = "location_latitude", alternate = ["latitude"])
    val locationLatitude: Double? = null,
    @SerializedName("title") val title: String? = null,
    @SerializedName("reason") val reason: String? = null,
    @SerializedName("occurred_at") val occurredAt: Long = 0L,
)

/**
 * The only business mutation surface shared by the receiver and Compose UI.
 * Operations are idempotent and use an optimistic resource version, so a
 * retry cannot silently overwrite a newer user change.
 */
class CalendarDomainService(
    private val context: Context,
    private val database: CalendarDatabase,
) {
    private val gson = Gson()

    suspend fun queryEvent(handleOrEventId: String): Event? {
        val scoped = database.scopedHandleDao().getByHandle(handleOrEventId)
            ?: database.scopedHandleDao().getByRawId(handleOrEventId)
        return database.eventDao().getByEventId(scoped?.raw_id ?: handleOrEventId)
    }

    suspend fun queryEvents(
        ids: Set<String> = emptySet(),
        exactTitle: String? = null,
        startTime: Long = Long.MIN_VALUE,
        endTime: Long = Long.MAX_VALUE,
        limit: Int = 200,
    ): List<Event> {
        require(endTime > startTime) { "end_time must be greater than start_time" }
        require(limit in 1..200) { "invalid result limit" }
        return database.eventDao().getAll()
            .asSequence()
            .filter { it.status != "cancelled" }
            .filter { ids.isEmpty() || it.event_id in ids || it.identifier in ids }
            .filter { exactTitle == null || it.title == exactTitle }
            .filter { it.start_time < endTime && it.end_time > startTime }
            .take(limit + 1)
            .toList()
            .also { require(it.size <= limit) { "query result exceeds $limit events" } }
    }

    suspend fun getOperation(operationId: String): CalendarOperationRecord? =
        database.calendarOperationDao().get(operationId)

    suspend fun createEvent(
        request: CreateEventRequest,
        operationId: String,
        actor: String,
    ): CalendarOperationReceipt {
        val fingerprint = fingerprint("create_event", request)
        val now = logicalNow()
        val result = database.withTransaction {
            database.calendarOperationDao().get(operationId)?.let {
                return@withTransaction replayOrReject(it, "create_event", fingerprint)
            }
            if (request.title.isBlank()) {
                return@withTransaction persistFailure(
                    operationId, "create_event", "", fingerprint, "missing_title")
            }
            val metadataError = validateMetadata(
                request.timeZone,
                request.calendarName,
                request.attendeeEmails,
                request.reminderMinutes,
            )
            if (metadataError != null) {
                return@withTransaction persistFailure(
                    operationId, "create_event", "", fingerprint, metadataError)
            }
            val collaborationError = validateCollaboration(request.conferenceUrl, request.rsvpStatus)
            if (collaborationError != null) {
                return@withTransaction persistFailure(operationId, "create_event", "", fingerprint, collaborationError)
            }
            val alignmentError = validateAlignment(
                request.eventType,
                request.locationLongitude,
                request.locationLatitude,
            )
            if (alignmentError != null) {
                return@withTransaction persistFailure(
                    operationId, "create_event", "", fingerprint, alignmentError)
            }
            val identifier = request.identifier.trim()
            if (identifier.isNotBlank() && database.eventDao().getByIdentifier(identifier) != null) {
                return@withTransaction persistFailure(
                    operationId, "create_event", "", fingerprint, "duplicate_identifier")
            }
            val startTime = if (request.isAllDay) {
                allDayStart(request.startTime, request.timeZone)
            } else {
                request.startTime
            }
            val endTime = if (request.isAllDay) {
                CalendarEditorPolicy.allDayExclusiveEnd(startTime, request.endTime, request.timeZone)
            } else {
                request.endTime
            }
            if (endTime <= startTime) {
                return@withTransaction persistFailure(
                    operationId, "create_event", "", fingerprint, "invalid_time_range")
            }
            val stableId = stableId(operationId)
            val eventId = "evt_$stableId"
            val handle = "event_handle_$stableId"
            val event = Event(
                event_id = eventId,
                title = request.title,
                start_time = startTime,
                end_time = endTime,
                location = request.location,
                location_longitude = request.locationLongitude,
                location_latitude = request.locationLatitude,
                description = request.description,
                recurrence_rule = request.recurrenceRule,
                excluded_dates = canonicalExcludedDates(request.excludedDates),
                is_all_day = request.isAllDay,
                identifier = identifier,
                event_type = request.eventType.trim().uppercase(),
                series_id = if (request.recurrenceRule.isBlank()) "" else eventId,
                series_role = if (request.recurrenceRule.isBlank()) "standalone" else "master",
                time_zone = request.timeZone.trim(),
                calendar_name = request.calendarName.trim(),
                attendees = canonicalAttendees(request.attendeeEmails),
                conference_url = request.conferenceUrl.trim(),
                rsvp_status = request.rsvpStatus.trim().ifBlank { "none" },
                reminders = canonicalReminders(request.reminderMinutes),
                source_app = request.sourceApp,
                source_reference = request.sourceReference,
                status = "confirmed",
                resource_version = 1,
                created_at = now,
                updated_at = now,
            )
            database.eventDao().insert(event)
            val sourceId = CalendarSourceCatalog.idFor(request.sourceApp)
            if (database.calendarSourceDao().getById(sourceId) == null) {
                database.calendarSourceDao().upsert(CalendarSourceCatalog.defaultFor(sourceId, now))
            }
            database.scopedHandleDao().insert(
                ScopedHandle(handle = handle, raw_id = eventId, handle_type = "event", created_at = now)
            )
            database.auditEventDao().insert(
                AuditEvent(
                    event_id = operationId,
                    event_type = "create_event",
                    details = gson.toJson(mapOf("event_id" to eventId, "handle" to handle, "actor" to actor)),
                    timestamp = now,
                )
            )
            val receipt = CalendarOperationReceipt(operationId, "create_event", eventId, handle, "succeeded", 0, 1)
            database.calendarOperationDao().insert(
                CalendarOperationRecord(operationId, "create_event", eventId, fingerprint,
                    receipt.status, 0, 1, gson.toJson(receipt), timestamp = now)
            )
            database.calendarOutboxDao().insert(
                CalendarOutboxRecord(operationId, "event_created", handle,
                    "Calendar event created: ${request.title}", actor, created_at = now)
            )
            receipt
        }
        val settled = settleSystemCalendarReadback(result)
        deliverPendingEffects(operationId)
        scheduleNextTemporalWake()
        return settled
    }

    suspend fun updateEvent(
        event: Event,
        title: String,
        startTime: Long,
        endTime: Long,
        location: String = "",
        description: String = "",
        recurrenceRule: String = "",
        timeZone: String? = null,
        calendarName: String? = null,
        attendeeEmails: List<String>? = null,
        reminderMinutes: List<Int>? = null,
        conferenceUrl: String? = null,
        rsvpStatus: String? = null,
        isAllDay: Boolean? = null,
        identifier: String? = null,
        eventType: String? = null,
        locationLongitude: Double? = null,
        locationLatitude: Double? = null,
        excludedDates: List<Long>? = null,
        operationId: String,
        actor: String,
        editScope: RecurringEditScope = RecurringEditScope.SERIES,
    ): CalendarOperationReceipt {
        if (editScope == RecurringEditScope.INSTANCE &&
            event.recurrence_rule.isNotBlank() && event.series_role == "master"
        ) {
            return updateRecurringInstance(
                event = event,
                title = title,
                startTime = startTime,
                endTime = endTime,
                location = location,
                description = description,
                timeZone = timeZone,
                calendarName = calendarName,
                attendeeEmails = attendeeEmails,
                reminderMinutes = reminderMinutes,
                conferenceUrl = conferenceUrl,
                rsvpStatus = rsvpStatus,
                operationId = operationId,
                actor = actor,
            )
        }
        val payload = mapOf(
            "event_id" to event.event_id,
            "expected_version" to event.resource_version,
            "title" to title.trim(),
            "start_time" to startTime,
            "end_time" to endTime,
            "location" to location.trim(),
            "description" to description.trim(),
            "recurrence_rule" to recurrenceRule.trim(),
            "time_zone" to (timeZone ?: event.time_zone),
            "calendar_name" to (calendarName ?: event.calendar_name),
            "attendees" to (attendeeEmails ?: parseAttendees(event.attendees)),
            "reminders" to (reminderMinutes ?: parseReminders(event.reminders)),
            "conference_url" to (conferenceUrl ?: event.conference_url).trim(),
            "rsvp_status" to (rsvpStatus ?: event.rsvp_status).trim(),
            "is_all_day" to (isAllDay ?: event.is_all_day),
            "identifier" to (identifier ?: event.identifier).trim(),
            "event_type" to (eventType ?: event.event_type).trim().uppercase(),
            "location_longitude" to (locationLongitude ?: event.location_longitude),
            "location_latitude" to (locationLatitude ?: event.location_latitude),
            "excluded_dates" to (excludedDates ?: parseLongList(event.excluded_dates)),
        )
        val fingerprint = fingerprint("update_event", payload)
        val now = logicalNow()
        val result = database.withTransaction {
            database.calendarOperationDao().get(operationId)?.let {
                return@withTransaction replayOrReject(it, "update_event", fingerprint)
            }
            val current = database.eventDao().getByEventId(event.event_id)
                ?: return@withTransaction persistFailure(operationId, "update_event", event.event_id, fingerprint, "not_found")
            if (current.resource_version != event.resource_version) {
                return@withTransaction persistFailure(operationId, "update_event", event.event_id, fingerprint, "conflict", current.resource_version, current.resource_version)
            }
            if (title.isBlank()) {
                return@withTransaction persistFailure(operationId, "update_event", event.event_id, fingerprint, "missing_title", current.resource_version, current.resource_version)
            }
            val resolvedTimeZone = timeZone ?: current.time_zone
            val resolvedIsAllDay = isAllDay ?: current.is_all_day
            val finalStart = if (resolvedIsAllDay) allDayStart(startTime, resolvedTimeZone) else startTime
            val finalEnd = if (resolvedIsAllDay) {
                CalendarEditorPolicy.allDayExclusiveEnd(finalStart, endTime, resolvedTimeZone)
            } else {
                endTime
            }
            if (finalEnd <= finalStart) {
                return@withTransaction persistFailure(operationId, "update_event", event.event_id, fingerprint, "invalid_time_range", current.resource_version, current.resource_version)
            }
            val resolvedCalendar = calendarName ?: current.calendar_name
            val resolvedAttendees = attendeeEmails ?: parseAttendees(current.attendees)
            val resolvedReminders = reminderMinutes ?: parseReminders(current.reminders)
            val resolvedConferenceUrl = (conferenceUrl ?: current.conference_url).trim()
            val resolvedRsvpStatus = (rsvpStatus ?: current.rsvp_status).trim().ifBlank { "none" }
            val resolvedIdentifier = (identifier ?: current.identifier).trim()
            val resolvedEventType = (eventType ?: current.event_type).trim().uppercase()
            val resolvedLongitude = locationLongitude ?: current.location_longitude
            val resolvedLatitude = locationLatitude ?: current.location_latitude
            val resolvedExcludedDates = excludedDates ?: parseLongList(current.excluded_dates)
            val alignmentError = validateAlignment(resolvedEventType, resolvedLongitude, resolvedLatitude)
            if (alignmentError != null) {
                return@withTransaction persistFailure(
                    operationId, "update_event", event.event_id, fingerprint, alignmentError,
                    current.resource_version, current.resource_version)
            }
            if (resolvedIdentifier.isNotBlank() && resolvedIdentifier != current.identifier &&
                database.eventDao().getByIdentifier(resolvedIdentifier) != null
            ) {
                return@withTransaction persistFailure(
                    operationId, "update_event", event.event_id, fingerprint, "duplicate_identifier",
                    current.resource_version, current.resource_version)
            }
            val metadataError = validateMetadata(
                resolvedTimeZone,
                resolvedCalendar,
                resolvedAttendees,
                resolvedReminders,
            )
            if (metadataError != null) {
                return@withTransaction persistFailure(
                    operationId, "update_event", event.event_id, fingerprint, metadataError,
                    current.resource_version, current.resource_version)
            }
            val collaborationError = validateCollaboration(resolvedConferenceUrl, resolvedRsvpStatus)
            if (collaborationError != null) {
                return@withTransaction persistFailure(
                    operationId, "update_event", event.event_id, fingerprint, collaborationError,
                    current.resource_version, current.resource_version)
            }
            val restoredStatus = if (current.status == "cancelled") "confirmed" else current.status
            val updated = current.copy(
                title = title.trim(),
                start_time = finalStart,
                end_time = finalEnd,
                location = location.trim(),
                location_longitude = resolvedLongitude,
                location_latitude = resolvedLatitude,
                description = description.trim(),
                recurrence_rule = recurrenceRule.trim(),
                excluded_dates = canonicalExcludedDates(resolvedExcludedDates),
                is_all_day = resolvedIsAllDay,
                identifier = resolvedIdentifier,
                event_type = resolvedEventType,
                time_zone = resolvedTimeZone.trim(),
                calendar_name = resolvedCalendar.trim(),
                attendees = canonicalAttendees(resolvedAttendees),
                reminders = canonicalReminders(resolvedReminders),
                conference_url = resolvedConferenceUrl,
                rsvp_status = resolvedRsvpStatus,
                status = restoredStatus,
                temporal_state = CalendarWorldPolicy.temporalState(restoredStatus, finalStart, finalEnd, now),
                status_reason = "",
                resource_version = current.resource_version + 1,
                updated_at = now,
            )
            database.eventDao().update(updated)
            database.auditEventDao().insert(AuditEvent(
                event_id = operationId,
                event_type = "update_event",
                details = gson.toJson(mapOf("event_id" to event.event_id, "actor" to actor)),
                timestamp = now,
            ))
            val receipt = CalendarOperationReceipt(operationId, "update_event", updated.event_id,
                database.scopedHandleDao().getByRawId(updated.event_id)?.handle ?: "",
                "succeeded", current.resource_version, updated.resource_version)
            database.calendarOperationDao().insert(CalendarOperationRecord(
                operationId, "update_event", updated.event_id, fingerprint,
                receipt.status, current.resource_version, updated.resource_version,
                gson.toJson(receipt), timestamp = now
            ))
            database.calendarOutboxDao().insert(CalendarOutboxRecord(
                operationId, "event_updated", receipt.handle,
                "Calendar event updated: ${updated.title}", actor, created_at = now
            ))
            receipt
        }
        val settled = settleSystemCalendarReadback(result)
        deliverPendingEffects(operationId)
        scheduleNextTemporalWake()
        return settled
    }

    /**
     * Materialize one edited occurrence as a CalendarContract-compatible exception.
     * The RRULE master is advanced to the next occurrence, so the UI and system
     * calendar never pretend that an instance edit rewrote the entire series.
     */
    private suspend fun updateRecurringInstance(
        event: Event,
        title: String,
        startTime: Long,
        endTime: Long,
        location: String,
        description: String,
        timeZone: String?,
        calendarName: String?,
        attendeeEmails: List<String>?,
        reminderMinutes: List<Int>?,
        conferenceUrl: String? = null,
        rsvpStatus: String? = null,
        operationId: String,
        actor: String,
    ): CalendarOperationReceipt {
        val payload = mapOf(
            "event_id" to event.event_id,
            "expected_version" to event.resource_version,
            "edit_scope" to "instance",
            "title" to title.trim(),
            "start_time" to startTime,
            "end_time" to endTime,
            "location" to location.trim(),
            "description" to description.trim(),
            "conference_url" to (conferenceUrl ?: event.conference_url).trim(),
            "rsvp_status" to (rsvpStatus ?: event.rsvp_status).trim(),
        )
        val fingerprint = fingerprint("update_event", payload)
        val now = logicalNow()
        val result = database.withTransaction {
            database.calendarOperationDao().get(operationId)?.let {
                return@withTransaction replayOrReject(it, "update_event", fingerprint)
            }
            val current = database.eventDao().getByEventId(event.event_id)
                ?: return@withTransaction persistFailure(operationId, "update_event", event.event_id, fingerprint, "not_found")
            if (current.resource_version != event.resource_version) {
                return@withTransaction persistFailure(operationId, "update_event", event.event_id, fingerprint, "conflict", current.resource_version, current.resource_version)
            }
            if (title.isBlank()) {
                return@withTransaction persistFailure(operationId, "update_event", event.event_id, fingerprint, "missing_title", current.resource_version, current.resource_version)
            }
            if (endTime <= startTime) {
                return@withTransaction persistFailure(operationId, "update_event", event.event_id, fingerprint, "invalid_time_range", current.resource_version, current.resource_version)
            }
            val resolvedTimeZone = timeZone ?: current.time_zone
            val resolvedCalendar = calendarName ?: current.calendar_name
            val resolvedAttendees = attendeeEmails ?: parseAttendees(current.attendees)
            val resolvedReminders = reminderMinutes ?: parseReminders(current.reminders)
            val resolvedConferenceUrl = (conferenceUrl ?: current.conference_url).trim()
            val resolvedRsvpStatus = (rsvpStatus ?: current.rsvp_status).trim().ifBlank { "none" }
            val metadataError = validateMetadata(resolvedTimeZone, resolvedCalendar, resolvedAttendees, resolvedReminders)
            if (metadataError != null) {
                return@withTransaction persistFailure(operationId, "update_event", event.event_id, fingerprint, metadataError, current.resource_version, current.resource_version)
            }
            val collaborationError = validateCollaboration(resolvedConferenceUrl, resolvedRsvpStatus)
            if (collaborationError != null) {
                return@withTransaction persistFailure(operationId, "update_event", event.event_id, fingerprint, collaborationError, current.resource_version, current.resource_version)
            }
            val seriesId = current.series_id.ifBlank { current.event_id }
            val exceptionId = "evt_${stableId("$operationId|instance")}"
            val exception = current.copy(
                id = 0,
                event_id = exceptionId,
                title = title.trim(),
                start_time = startTime,
                end_time = endTime,
                location = location.trim(),
                description = description.trim(),
                recurrence_rule = "",
                series_id = seriesId,
                series_role = "exception",
                original_instance_start = current.start_time,
                time_zone = resolvedTimeZone.trim(),
                calendar_name = resolvedCalendar.trim(),
                attendees = canonicalAttendees(resolvedAttendees),
                reminders = canonicalReminders(resolvedReminders),
                conference_url = resolvedConferenceUrl,
                rsvp_status = resolvedRsvpStatus,
                resource_version = 1,
                temporal_state = CalendarWorldPolicy.temporalState(current.status, startTime, endTime, now),
                updated_at = now,
                created_at = now,
            )
            database.eventDao().insert(exception)
            database.scopedHandleDao().insert(
                ScopedHandle(
                    handle = "event_handle_${stableId(exceptionId)}",
                    raw_id = exceptionId,
                    handle_type = "event",
                    created_at = now,
                )
            )
            val advance = recurringAdvanceMs(current.recurrence_rule)
            val master = current.copy(
                start_time = current.start_time + advance,
                end_time = current.end_time + advance,
                resource_version = current.resource_version + 1,
                temporal_state = CalendarWorldPolicy.temporalState(current.status, current.start_time + advance, current.end_time + advance, now),
                updated_at = now,
            )
            database.eventDao().update(master)
            database.auditEventDao().insert(AuditEvent(
                event_id = operationId,
                event_type = "update_recurring_instance",
                details = gson.toJson(mapOf(
                    "series_id" to seriesId,
                    "master_event_id" to current.event_id,
                    "exception_event_id" to exceptionId,
                    "original_instance_start" to current.start_time,
                    "actor" to actor,
                )),
                timestamp = now,
            ))
            val handle = "event_handle_${stableId(exceptionId)}"
            val receipt = CalendarOperationReceipt(operationId, "update_event", exceptionId, handle, "succeeded", current.resource_version, master.resource_version)
            database.calendarOperationDao().insert(CalendarOperationRecord(
                operationId, "update_event", exceptionId, fingerprint, receipt.status,
                current.resource_version, master.resource_version, gson.toJson(receipt), timestamp = now,
            ))
            database.calendarOutboxDao().insert(CalendarOutboxRecord(
                operationId, "event_instance_updated", handle,
                "Calendar occurrence updated: ${exception.title}", actor, created_at = now,
            ))
            receipt
        }
        val settled = settleSystemCalendarReadback(result)
        deliverPendingEffects(operationId)
        scheduleNextTemporalWake()
        return settled
    }

    private fun recurringAdvanceMs(rule: String): Long = when {
        rule.contains("FREQ=DAILY", ignoreCase = true) -> 86_400_000L
        rule.contains("FREQ=MONTHLY", ignoreCase = true) -> 30L * 86_400_000L
        rule.contains("FREQ=YEARLY", ignoreCase = true) -> 365L * 86_400_000L
        else -> 7L * 86_400_000L
    }

    suspend fun cancelEvent(
        handleOrEventId: String,
        expectedVersion: Int,
        operationId: String,
        actor: String,
    ): CalendarOperationReceipt {
        val fingerprint = fingerprint("cancel_event", mapOf(
            "handle_or_event_id" to handleOrEventId,
            "expected_version" to expectedVersion,
        ))
        val now = logicalNow()
        val result = database.withTransaction {
            database.calendarOperationDao().get(operationId)?.let {
                return@withTransaction replayOrReject(it, "cancel_event", fingerprint)
            }
            val scoped = database.scopedHandleDao().getByHandle(handleOrEventId)
                ?: database.scopedHandleDao().getByRawId(handleOrEventId)
            val eventId = scoped?.raw_id ?: handleOrEventId
            val event = database.eventDao().getByEventId(eventId)
            if (event == null) {
                return@withTransaction persistFailure(
                    operationId, "cancel_event", eventId, fingerprint, "not_found")
            }
            if (event.resource_version != expectedVersion) {
                return@withTransaction persistFailure(operationId, "cancel_event", event.event_id,
                    fingerprint, "conflict", event.resource_version, event.resource_version)
            }
            if (event.status == "cancelled") {
                val receipt = CalendarOperationReceipt(operationId, "cancel_event", event.event_id,
                    scoped?.handle ?: "", "succeeded", event.resource_version, event.resource_version)
                database.calendarOperationDao().insert(
                    CalendarOperationRecord(operationId, "cancel_event", event.event_id, fingerprint,
                        receipt.status, event.resource_version, event.resource_version,
                        gson.toJson(receipt), timestamp = now)
                )
                return@withTransaction receipt
            }
            val updated = event.copy(status = "cancelled", temporal_state = CalendarWorldPolicy.CANCELLED,
                status_reason = "Cancelled by user", resource_version = event.resource_version + 1,
                updated_at = now)
            database.eventDao().update(updated)
            database.auditEventDao().insert(
                AuditEvent(
                    event_id = operationId,
                    event_type = "cancel_event",
                    details = gson.toJson(mapOf("event_id" to event.event_id, "actor" to actor)),
                    timestamp = now,
                )
            )
            val receipt = CalendarOperationReceipt(operationId, "cancel_event", event.event_id,
                scoped?.handle ?: "", "succeeded", event.resource_version, updated.resource_version)
            database.calendarOperationDao().insert(
                CalendarOperationRecord(operationId, "cancel_event", event.event_id, fingerprint,
                    receipt.status, event.resource_version, updated.resource_version,
                    gson.toJson(receipt), timestamp = now)
            )
            database.calendarOutboxDao().insert(
                CalendarOutboxRecord(operationId, "event_cancelled", scoped?.handle ?: "",
                    "Calendar event cancelled", actor, created_at = now)
            )
            receipt
        }
        val settled = settleSystemCalendarReadback(result)
        deliverPendingEffects(operationId)
        scheduleNextTemporalWake()
        return settled
    }

    /**
     * Creates a local calendar source (account). The source id is derived from
     * the account name so a human-chosen name stays stable across replays.
     */
    suspend fun createCalendar(
        request: CreateCalendarRequest,
        operationId: String,
        actor: String,
    ): CalendarOperationReceipt {
        val fingerprint = fingerprint("create_calendar", request)
        val now = logicalNow()
        return database.withTransaction {
            database.calendarOperationDao().get(operationId)?.let {
                return@withTransaction replayOrReject(it, "create_calendar", fingerprint)
            }
            val name = request.name.trim()
            if (name.isBlank()) {
                return@withTransaction persistFailure(
                    operationId, "create_calendar", "", fingerprint, "missing_name")
            }
            val type = request.type.trim().uppercase()
            if (type !in CALENDAR_TYPES) {
                return@withTransaction persistFailure(
                    operationId, "create_calendar", "", fingerprint, "invalid_calendar_type")
            }
            val sourceId = calendarSourceId(name)
            if (database.calendarSourceDao().getById(sourceId) != null) {
                return@withTransaction persistFailure(
                    operationId, "create_calendar", sourceId, fingerprint, "already_exists")
            }
            database.calendarSourceDao().upsert(
                CalendarSource(
                    source_id = sourceId,
                    display_name = request.displayName.trim().ifBlank { name },
                    account_name = name,
                    source_type = type,
                    color_argb = request.colorArgb ?: DEFAULT_CALENDAR_COLOR,
                    enable_reminder = request.enableReminder,
                    visible = true,
                    resource_version = 1,
                    updated_at = now,
                )
            )
            database.auditEventDao().insert(
                AuditEvent(
                    event_id = operationId,
                    event_type = "create_calendar",
                    details = gson.toJson(mapOf("source_id" to sourceId, "actor" to actor)),
                    timestamp = now,
                )
            )
            val receipt = CalendarOperationReceipt(
                operationId, "create_calendar", sourceId, "", "succeeded", 0, 1)
            database.calendarOperationDao().insert(
                CalendarOperationRecord(operationId, "create_calendar", sourceId, fingerprint,
                    receipt.status, 0, 1, gson.toJson(receipt), timestamp = now)
            )
            receipt
        }
    }

    /** Sets calendar source config (color / displayName / enableReminder). */
    suspend fun setCalendarConfig(
        sourceId: String,
        colorArgb: Int?,
        displayName: String?,
        enableReminder: Boolean?,
        expectedVersion: Int?,
        operationId: String,
        actor: String,
    ): CalendarOperationReceipt {
        val payload = mapOf(
            "source_id" to sourceId,
            "color_argb" to colorArgb,
            "display_name" to displayName?.trim(),
            "enable_reminder" to enableReminder,
            "expected_version" to expectedVersion,
        )
        val fingerprint = fingerprint("set_calendar_config", payload)
        val now = logicalNow()
        return database.withTransaction {
            database.calendarOperationDao().get(operationId)?.let {
                return@withTransaction replayOrReject(it, "set_calendar_config", fingerprint)
            }
            val current = database.calendarSourceDao().getById(sourceId)
                ?: return@withTransaction persistFailure(
                    operationId, "set_calendar_config", sourceId, fingerprint, "not_found")
            if (expectedVersion != null && expectedVersion != current.resource_version) {
                return@withTransaction persistFailure(
                    operationId, "set_calendar_config", sourceId, fingerprint, "conflict",
                    current.resource_version, current.resource_version)
            }
            if (colorArgb == null && displayName == null && enableReminder == null) {
                return@withTransaction persistFailure(
                    operationId, "set_calendar_config", sourceId, fingerprint, "empty_config",
                    current.resource_version, current.resource_version)
            }
            val resolvedName = displayName?.trim()?.takeIf { it.isNotBlank() } ?: current.display_name
            val changed = database.calendarSourceDao().updateConfig(
                sourceId = sourceId,
                displayName = resolvedName,
                colorArgb = colorArgb ?: current.color_argb,
                enableReminder = enableReminder ?: current.enable_reminder,
                expectedVersion = current.resource_version,
                now = now,
            )
            if (changed != 1) {
                return@withTransaction persistFailure(
                    operationId, "set_calendar_config", sourceId, fingerprint, "conflict",
                    current.resource_version, current.resource_version)
            }
            database.auditEventDao().insert(
                AuditEvent(
                    event_id = operationId,
                    event_type = "set_calendar_config",
                    details = gson.toJson(mapOf("source_id" to sourceId, "actor" to actor)),
                    timestamp = now,
                )
            )
            val receipt = CalendarOperationReceipt(
                operationId, "set_calendar_config", sourceId, "", "succeeded",
                current.resource_version, current.resource_version + 1)
            database.calendarOperationDao().insert(
                CalendarOperationRecord(operationId, "set_calendar_config", sourceId, fingerprint,
                    receipt.status, current.resource_version, current.resource_version + 1,
                    gson.toJson(receipt), timestamp = now)
            )
            receipt
        }
    }

    /**
     * Applies an evaluator-owned external calendar fact through the same Room,
     * audit, outbox and notification path as GUI changes. This transport is not
     * registered as an Agent capability.
     */
    suspend fun applyWorldEvent(world: CalendarWorldEvent): CalendarOperationReceipt {
        val worldId = world.eventId.trim()
        if (worldId.isBlank()) {
            return CalendarOperationReceipt("", "world_event", world.calendarEventId,
                status = "rejected", error = "missing_event_id")
        }
        val operationId = "world_$worldId"
        val requestFingerprint = fingerprint("world_event", world)
        val fallbackNow = logicalNow()
        val result = database.withTransaction {
            database.calendarOperationDao().get(operationId)?.let {
                return@withTransaction replayOrReject(it, "world_event", requestFingerprint)
            }
            val ledgerKey = WorldEventTransport.ledgerKey(worldId)
            if (database.appRuntimeStateDao().getByKey(ledgerKey) != null) {
                val event = database.eventDao().getByEventId(world.calendarEventId)
                return@withTransaction CalendarOperationReceipt(
                    operationId,
                    "world_event",
                    world.calendarEventId,
                    event?.let { database.scopedHandleDao().getByRawId(it.event_id)?.handle }.orEmpty(),
                    "succeeded",
                    event?.resource_version ?: 0,
                    event?.resource_version ?: 0,
                    duplicate = true,
                )
            }
            val event = database.eventDao().getByEventId(world.calendarEventId)
                ?: return@withTransaction persistFailure(
                    operationId, "world_event", world.calendarEventId, requestFingerprint, "not_found")
            val nextStatus = world.status ?: event.status
            if (nextStatus !in setOf("confirmed", "cancelled")) {
                return@withTransaction persistFailure(
                    operationId, "world_event", event.event_id, requestFingerprint, "invalid_status",
                    event.resource_version, event.resource_version)
            }
            val start = world.startTime ?: event.start_time
            val end = world.endTime ?: if (world.startTime != null) {
                event.end_time + (start - event.start_time)
            } else {
                event.end_time
            }
            if (end <= start) {
                return@withTransaction persistFailure(
                    operationId, "world_event", event.event_id, requestFingerprint, "invalid_time_range",
                    event.resource_version, event.resource_version)
            }
            val now = world.occurredAt.takeIf { it > 0L } ?: fallbackNow
            val longitude = world.locationLongitude ?: event.location_longitude
            val latitude = world.locationLatitude ?: event.location_latitude
            val alignmentError = validateAlignment(event.event_type, longitude, latitude)
            if (alignmentError != null) {
                return@withTransaction persistFailure(
                    operationId, "world_event", event.event_id, requestFingerprint, alignmentError,
                    event.resource_version, event.resource_version)
            }
            val updated = event.copy(
                title = world.title ?: event.title,
                start_time = start,
                end_time = end,
                location = world.location ?: event.location,
                location_longitude = longitude,
                location_latitude = latitude,
                status = nextStatus,
                temporal_state = CalendarWorldPolicy.temporalState(nextStatus, start, end, now),
                sync_state = "synced",
                status_reason = world.reason ?: event.status_reason,
                resource_version = event.resource_version + 1,
                updated_at = now,
            )
            database.eventDao().update(updated)
            database.appRuntimeStateDao().insert(AppRuntimeState(ledgerKey, now.toString(), now))
            database.appRuntimeStateDao().insert(AppRuntimeState("last_sync_at", now.toString(), now))
            database.appRuntimeStateDao().insert(AppRuntimeState("logical_time_ms", now.toString(), now))
            val handle = database.scopedHandleDao().getByRawId(event.event_id)?.handle.orEmpty()
            database.auditEventDao().insert(
                AuditEvent(
                    event_id = operationId,
                    event_type = "calendar_world_event",
                    details = gson.toJson(mapOf(
                        "world_event_id" to worldId,
                        "calendar_event_id" to event.event_id,
                        "before_status" to event.status,
                        "after_status" to updated.status,
                        "start_time" to updated.start_time,
                    )),
                    timestamp = now,
                )
            )
            val receipt = CalendarOperationReceipt(
                operationId, "world_event", event.event_id, handle, "succeeded",
                event.resource_version, updated.resource_version)
            database.calendarOperationDao().insert(
                CalendarOperationRecord(operationId, "world_event", event.event_id, requestFingerprint,
                    receipt.status, event.resource_version, updated.resource_version,
                    gson.toJson(receipt), timestamp = now)
            )
            database.calendarOutboxDao().insert(
                CalendarOutboxRecord(
                    operationId,
                    if (nextStatus == "cancelled") "event_cancelled_external" else "event_changed_external",
                    handle,
                    calendarWorldSummary(updated),
                    "calendar_sync",
                    created_at = now,
                )
            )
            receipt
        }
        val settled = settleSystemCalendarReadback(result)
        deliverPendingEffects(operationId)
        scheduleNextTemporalWake()
        return settled
    }

    suspend fun reconcileTime(
        now: Long? = null,
        emitNotifications: Boolean = true,
    ): Int {
        val effectiveNow = now ?: logicalNow()
        val changed = database.withTransaction {
            database.eventDao().getAll().mapNotNull { event ->
                val state = CalendarWorldPolicy.temporalState(
                    event.status, event.start_time, event.end_time, effectiveNow)
                if (state == event.temporal_state) return@mapNotNull null
                val updated = event.copy(
                    temporal_state = state,
                    resource_version = event.resource_version + 1,
                    updated_at = effectiveNow,
                )
                database.eventDao().update(updated)
                database.auditEventDao().insert(
                    AuditEvent(
                        event_id = "time_${event.event_id}_$effectiveNow",
                        event_type = "calendar_time_transition",
                        details = gson.toJson(mapOf(
                            "calendar_event_id" to event.event_id,
                            "from" to event.temporal_state,
                            "to" to state,
                        )),
                        timestamp = effectiveNow,
                    )
                )
                updated
            }
        }
        if (emitNotifications) {
            changed.forEach { event ->
                val notification = CalendarWorldPolicy.temporalNotification(
                    event.temporal_state,
                    event.title,
                ) ?: return@forEach
                EffectEmitter.emit(
                    context,
                    "com.dynamicworld.calendar",
                    notification.effectType,
                    database.scopedHandleDao().getByRawId(event.event_id)?.handle.orEmpty(),
                    notification.summary,
                    "android_alarm",
                    eventTime = effectiveNow,
                )
            }
        }
        scheduleNextTemporalWake(effectiveNow)
        return changed.size
    }

    private suspend fun scheduleNextTemporalWake(now: Long? = null) {
        val effectiveNow = now ?: logicalNow()
        val next = database.eventDao().getAll().mapNotNull { event ->
            CalendarWorldPolicy.nextTransitionAt(
                event.status, event.start_time, event.end_time, effectiveNow)
        }.minOrNull()
        OsWakeScheduler.schedule(
            context,
            TIME_ACTION,
            "com.dynamicworld.calendar.receiver.CalendarTimeReceiver",
            next,
            34018,
        )
    }

    private fun calendarWorldSummary(event: Event): String = when (event.status) {
        "cancelled" -> "Calendar update: ${event.title} was cancelled"
        else -> "Calendar update: ${event.title} changed"
    } + event.status_reason.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()

    suspend fun deliverPendingEffects(operationId: String? = null) {
        val rows = if (operationId == null) {
            database.calendarOutboxDao().pending()
        } else {
            listOfNotNull(database.calendarOutboxDao().get(operationId)).filter { it.status == "pending" }
        }
        rows.forEach { row ->
            try {
                EffectEmitter.emit(
                    context, "com.dynamicworld.calendar", row.effect_type, row.object_handle,
                    row.summary, row.source, eventTime = row.created_at,
                )
                database.calendarOutboxDao().markDelivered(row.operation_id, logicalNow())
            } catch (e: Exception) {
                database.calendarOutboxDao().markFailed(
                    row.operation_id, e.message ?: e.javaClass.simpleName)
            }
        }
    }

    /**
     * Mirrors the latest committed App state into Android's public calendar
     * service. This method deliberately reads Room only after acquiring the
     * process-wide mirror mutex, so overlapping GUI/world mutations converge
     * on the newest committed snapshot rather than replaying a stale one.
     */
    suspend fun syncSystemCalendar(): SystemCalendarSyncResult =
        syncSystemCalendar(resetOwnedCalendars = false)

    /** Exact episode-boundary reset; normal edits must use [syncSystemCalendar]. */
    suspend fun resetSystemCalendar(): SystemCalendarSyncResult =
        syncSystemCalendar(resetOwnedCalendars = true)

    private suspend fun syncSystemCalendar(
        resetOwnedCalendars: Boolean,
    ): SystemCalendarSyncResult = calendarSyncMutex.withLock {
        val episodeId = database.appRuntimeStateDao().getByKey("episode_id")?.value.orEmpty()
        if (episodeId.isBlank()) {
            return@withLock SystemCalendarSyncResult(false, error = "missing_episode")
        }
        database.eventDao().updateAllSyncState("pending")
        val repository = SystemCalendarRepository(context)
        val events = database.eventDao().getAll()
        val result = if (resetOwnedCalendars) {
            repository.resetAll(events = events, episodeId = episodeId)
        } else {
            repository.syncAll(events = events, episodeId = episodeId)
        }
        database.eventDao().updateAllSyncState(if (result.succeeded) "synced" else "failed")
        if (!result.succeeded) {
            Log.w(TAG, "CalendarContract mirror unavailable: ${result.error}")
        }
        result
    }

    /**
     * Qualifies an App-level success with a real CalendarContract readback.
     *
     * The preliminary receipt is persisted in the Room transaction with
     * systemReadbackVerified=false. A crash before this method finishes is
     * therefore fail-closed. Replaying the same operation ID retries only the
     * mirror/readback and cannot duplicate the App mutation.
     */
    private suspend fun settleSystemCalendarReadback(
        receipt: CalendarOperationReceipt,
    ): CalendarOperationReceipt {
        if (receipt.status != "succeeded") return receipt
        if (receipt.duplicate && receipt.systemReadbackVerified) return receipt

        val sync = try {
            syncSystemCalendar()
        } catch (error: Exception) {
            Log.w(TAG, "CalendarContract mirror/readback failed", error)
            SystemCalendarSyncResult(
                succeeded = false,
                error = "calendar_provider_${error.javaClass.simpleName}",
            )
        }
        val settled = CalendarSystemReadbackPolicy.settle(receipt, sync)
        val updated = database.calendarOperationDao().updateReceipt(
            receipt.operationId,
            gson.toJson(settled.copy(duplicate = false)),
        )
        check(updated == 1) { "calendar_operation_receipt_missing" }
        return settled
    }

    private suspend fun persistFailure(
        operationId: String,
        type: String,
        eventId: String,
        fingerprint: String,
        error: String,
        before: Int = 0,
        after: Int = before,
    ): CalendarOperationReceipt {
        val receipt = CalendarOperationReceipt(operationId, type, eventId, "", if (error == "conflict") "conflict" else "rejected",
            before, after, false, error)
        database.calendarOperationDao().insert(
            CalendarOperationRecord(operationId, type, eventId, fingerprint,
                receipt.status, before, after, gson.toJson(receipt), timestamp = logicalNow())
        )
        return receipt
    }

    private fun receiptFromRecord(record: CalendarOperationRecord, duplicate: Boolean): CalendarOperationReceipt {
        return try {
            gson.fromJson(record.receipt_json, CalendarOperationReceipt::class.java).copy(duplicate = duplicate)
        } catch (_: Exception) {
            CalendarOperationReceipt(record.operation_id, record.operation_type, record.event_id, "",
                record.status, record.before_version, record.after_version, duplicate)
        }
    }

    private fun replayOrReject(
        record: CalendarOperationRecord,
        expectedType: String,
        expectedFingerprint: String,
    ): CalendarOperationReceipt {
        if (record.operation_type != expectedType || record.request_fingerprint != expectedFingerprint) {
            return CalendarOperationReceipt(
                record.operation_id, expectedType, record.event_id, status = "rejected",
                beforeVersion = record.before_version, afterVersion = record.after_version,
                duplicate = true, error = "idempotency_key_mismatch",
            )
        }
        return receiptFromRecord(record, duplicate = true)
    }

    private fun fingerprint(type: String, payload: Any): String =
        sha256(gson.toJson(mapOf("type" to type, "payload" to payload)))

    private fun stableId(raw: String): String = sha256(raw).take(32)

    private fun validateMetadata(
        timeZone: String,
        calendarName: String,
        attendeeEmails: List<String>,
        reminderMinutes: List<Int>,
    ): String? = when {
        timeZone.trim() !in AVAILABLE_TIME_ZONES -> "invalid_timezone"
        calendarName.trim().isBlank() -> "missing_calendar"
        attendeeEmails.any { !EMAIL_PATTERN.matches(it.trim()) } -> "invalid_attendee"
        // HarmonyOS reminderTime semantics: x minutes early, negative = delayed.
        reminderMinutes.any { it !in -10_080..10_080 } -> "invalid_reminder"
        else -> null
    }

    private fun validateAlignment(
        eventType: String,
        longitude: Double?,
        latitude: Double?,
    ): String? = when {
        eventType.trim().uppercase() !in EVENT_TYPES -> "invalid_event_type"
        longitude != null && longitude !in -180.0..180.0 -> "invalid_location"
        latitude != null && latitude !in -90.0..90.0 -> "invalid_location"
        else -> null
    }

    /** All-day start: the 00:00 boundary of the given day in the event zone. */
    private fun allDayStart(timeMs: Long, zoneId: String): Long =
        dayBoundary(timeMs, zoneId)

    private fun dayBoundary(timeMs: Long, zoneId: String): Long {
        val zone = try {
            TimeZone.getTimeZone(zoneId.trim().ifBlank { "UTC" })
        } catch (_: Exception) {
            TimeZone.getTimeZone("UTC")
        }
        return java.util.GregorianCalendar(zone).apply {
            timeInMillis = timeMs
            set(java.util.Calendar.HOUR_OF_DAY, 0)
            set(java.util.Calendar.MINUTE, 0)
            set(java.util.Calendar.SECOND, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    private fun calendarSourceId(name: String): String = name
        .lowercase()
        .replace(Regex("[^a-z0-9]+"), "_")
        .trim('_')
        .ifBlank { "calendar" }

    private fun canonicalExcludedDates(values: List<Long>): String = values
        .distinct()
        .sorted()
        .joinToString(",")

    private fun validateCollaboration(conferenceUrl: String, rsvpStatus: String): String? = when {
        conferenceUrl.isNotBlank() && !conferenceUrl.startsWith("https://") -> "invalid_conference_url"
        rsvpStatus !in setOf("none", "accepted", "tentative", "declined") -> "invalid_rsvp_status"
        else -> null
    }

    private fun canonicalAttendees(values: List<String>): String = values
        .map { it.trim().lowercase() }
        .filter { it.isNotBlank() }
        .distinct()
        .sorted()
        .joinToString(",")

    private fun canonicalReminders(values: List<Int>): String = values
        .distinct()
        .sorted()
        .joinToString(",")

    private fun parseAttendees(value: String): List<String> = value
        .split(',')
        .map { it.trim() }
        .filter { it.isNotBlank() }

    private fun parseReminders(value: String): List<Int> = value
        .split(',')
        .mapNotNull { it.trim().toIntOrNull() }

    private fun parseLongList(value: String): List<Long> = value
        .split(',')
        .mapNotNull { it.trim().toLongOrNull() }

    private fun sha256(raw: String): String = MessageDigest.getInstance("SHA-256")
        .digest(raw.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    private suspend fun logicalNow(): Long =
        currentLogicalTime()
            ?: error("Calendar scenario clock is unavailable")

    suspend fun currentLogicalTime(): Long? = database.appRuntimeStateDao()
        .getByKey("logical_time_ms")
        ?.value
        ?.toLongOrNull()
        ?.takeIf { it > 0L }
        ?.let { com.dynamicworld.systemstate.AppClock.now(it) }

    companion object {
        const val TIME_ACTION = "com.dynamicworld.calendar.TIME_TRANSITION"
        private const val TAG = "CalendarDomainService"
        private const val DAY_MS = 86_400_000L
        private const val DEFAULT_CALENDAR_COLOR = 0xFF0A59F7.toInt()
        private val EVENT_TYPES = setOf("NORMAL", "IMPORTANT")
        private val CALENDAR_TYPES = setOf("LOCAL", "EMAIL", "BIRTHDAY", "CALDAV", "SUBSCRIBED")
        private val calendarSyncMutex = Mutex()
        private val AVAILABLE_TIME_ZONES = TimeZone.getAvailableIDs().toSet()
        private val EMAIL_PATTERN = Regex("^[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)+$")
    }
}
