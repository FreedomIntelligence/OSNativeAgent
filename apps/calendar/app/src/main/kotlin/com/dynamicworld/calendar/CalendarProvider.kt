package com.dynamicworld.calendar

import android.content.ContentProvider
import android.content.ContentValues
import android.content.UriMatcher
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Binder
import android.os.Process
import android.os.Bundle
import android.util.Base64
import androidx.room.withTransaction
import com.google.gson.Gson
import com.dynamicworld.calendar.database.CalendarDatabase
import com.dynamicworld.calendar.domain.CalendarDomainService
import com.dynamicworld.calendar.domain.CreateEventRequest
import com.dynamicworld.calendar.domain.RecurringEditScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/** Structured Calendar capability boundary used by the host ToolGateway. */
class CalendarProvider : ContentProvider() {

    /** Authenticate on the Binder thread, before any coroutine changes caller identity. */
    private fun authorizeWorldCaller() {
        val uid = Binder.getCallingUid()
        if (uid != 0 && uid != 2000 && uid != Process.myUid()) {
            throw SecurityException("world control requires shell or app UID")
        }
    }

    companion object {
        const val AUTHORITY = "com.dynamicworld.calendar.provider"
        val EVENTS_URI: Uri = Uri.parse("content://$AUTHORITY/events")
        val SOURCES_URI: Uri = Uri.parse("content://$AUTHORITY/sources")
        val OPERATIONS_URI: Uri = Uri.parse("content://$AUTHORITY/operations")
        private const val EVENTS = 1
        private const val OPERATIONS = 2
        private const val SOURCES = 3
        private val matcher = UriMatcher(UriMatcher.NO_MATCH).apply {
            addURI(AUTHORITY, "events", EVENTS)
            addURI(AUTHORITY, "sources", SOURCES)
            addURI(AUTHORITY, "operations", OPERATIONS)
        }
    }

    private lateinit var database: CalendarDatabase
    private lateinit var service: CalendarDomainService
    private val gson = Gson()

    override fun onCreate(): Boolean {
        val appContext = context?.applicationContext ?: return false
        database = CalendarDatabase.getDatabase(appContext)
        service = CalendarDomainService(appContext, database)
        // Never flush a previous episode from ContentProvider.onCreate(): the
        // process may have been cold-started specifically to receive RESET,
        // before that receiver has cleared the App outbox. Mutation replay is
        // already operation-keyed and retries its own pending delivery.
        return true
    }

    override fun query(uri: Uri, projection: Array<String>?, selection: String?,
                       selectionArgs: Array<String>?, sortOrder: String?): Cursor? {
        authorizeWorldCaller()
        return queryWorld(uri, projection, selection, selectionArgs, sortOrder)
    }

    private fun queryWorld(uri: Uri, projection: Array<String>?, selection: String?,
                       selectionArgs: Array<String>?, sortOrder: String?): Cursor? = runBlocking(Dispatchers.IO) {
        when (matcher.match(uri)) {
            EVENTS -> {
                val rows = database.eventDao().getAll()
                MatrixCursor(arrayOf("event_id", "title", "start_time", "end_time", "location", "description",
                    "recurrence_rule", "time_zone", "calendar_name", "attendees", "reminders", "status",
                    "series_id", "series_role", "original_instance_start", "conference_url", "rsvp_status", "temporal_state", "sync_state", "status_reason", "resource_version", "source_app", "source_reference", "updated_at",
                    "identifier", "event_type", "is_all_day", "excluded_dates", "location_longitude", "location_latitude")).apply {
                    rows.forEach { e -> addRow(arrayOf(e.event_id, e.title, e.start_time, e.end_time, e.location,
                        e.description, e.recurrence_rule, e.time_zone, e.calendar_name, e.attendees, e.reminders,
                        e.status, e.series_id, e.series_role, e.original_instance_start, e.conference_url, e.rsvp_status,
                        e.temporal_state, e.sync_state, e.status_reason,
                        e.resource_version, e.source_app, e.source_reference, e.updated_at,
                        e.identifier, e.event_type, if (e.is_all_day) 1 else 0, e.excluded_dates,
                        e.location_longitude, e.location_latitude)) }
                }
            }
            SOURCES -> {
                val rows = database.calendarSourceDao().getAll()
                MatrixCursor(arrayOf("source_id", "display_name", "account_name", "source_type", "color_argb", "enable_reminder", "visible", "resource_version", "updated_at")).apply {
                    rows.forEach { source ->
                        addRow(arrayOf(source.source_id, source.display_name, source.account_name, source.source_type,
                            source.color_argb, if (source.enable_reminder) 1 else 0,
                            if (source.visible) 1 else 0, source.resource_version, source.updated_at))
                    }
                }
            }
            OPERATIONS -> {
                val limit = uri.getQueryParameter("limit")?.toIntOrNull()?.coerceIn(1, 500) ?: 50
                val rows = database.calendarOperationDao().list(limit)
                MatrixCursor(arrayOf("operation_id", "operation_type", "event_id", "status", "before_version",
                    "after_version", "receipt_json", "timestamp", "observed_at_ms")).apply {
                    rows.forEach { r -> addRow(arrayOf(r.operation_id, r.operation_type, r.event_id, r.status,
                        r.before_version, r.after_version, r.receipt_json, r.timestamp, r.observed_at_ms)) }
                }
            }
            else -> null
        }
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        authorizeWorldCaller()
        return callWorld(method, arg, extras)
    }

    private fun callWorld(method: String, arg: String?, extras: Bundle?): Bundle = runBlocking(Dispatchers.IO) {
        val input = extras ?: Bundle()
        val episodeBefore = database.appRuntimeStateDao().getByKey("episode_id")?.value
        val expectedEpisode = input.getString("expected_episode_id")?.trim()
            ?.takeIf { it.isNotEmpty() }
        val rawResult = if (
            method != "calendar_reset_status" && episodeBefore.isNullOrBlank()
        ) {
            failure("capability_reset_in_progress")
        } else if (
            method != "calendar_reset_status" &&
            expectedEpisode != null && expectedEpisode != episodeBefore
        ) {
            failure("capability_episode_mismatch")
        } else try {
            when (method) {
                "calendar_snapshot_v1" -> {
                    val payload = JSONObject().apply {
                        put("events", JSONArray(gson.toJson(buildEventRows())))
                    }.toString().toByteArray(Charsets.UTF_8)
                    Bundle().apply {
                        putBoolean("ok", true)
                        putInt("schema_version", 1)
                        putString("consistency_class", "room_atomic")
                        putString("snapshot_b64", Base64.encodeToString(payload, Base64.NO_WRAP))
                    }
                }
                "calendar_get_event" -> {
                    val handle = input.getString("handle") ?: arg ?: ""
                    val event = service.queryEvent(handle)
                    if (event == null) failure("not_found") else Bundle().apply {
                        putBoolean("ok", true)
                        putString("event_id", event.event_id)
                        putString("title", event.title)
                        putLong("start_time", event.start_time)
                        putLong("end_time", event.end_time)
                        putString("location", event.location)
                        putString("description", event.description)
                        putString("recurrence_rule", event.recurrence_rule)
                        putString("series_id", event.series_id)
                        putString("series_role", event.series_role)
                        if (event.original_instance_start != null) putLong("original_instance_start", event.original_instance_start)
                        putString("time_zone", event.time_zone)
                        putString("calendar_name", event.calendar_name)
                        putString("attendees", event.attendees)
                        putString("conference_url", event.conference_url)
                        putString("rsvp_status", event.rsvp_status)
                        putString("reminders", event.reminders)
                        putString("status", event.status)
                        putString("identifier", event.identifier)
                        putString("event_type", event.event_type)
                        putBoolean("is_all_day", event.is_all_day)
                        putString("excluded_dates", event.excluded_dates)
                        event.location_longitude?.let { putDouble("location_longitude", it) }
                        event.location_latitude?.let { putDouble("location_latitude", it) }
                        putString("temporal_state", event.temporal_state)
                        putString("sync_state", event.sync_state)
                        putString("status_reason", event.status_reason)
                        putInt("resource_version", event.resource_version)
                        putString("source_app", event.source_app)
                        putString("source_reference", event.source_reference)
                    }
                }
                "calendar_list_events" -> {
                    Bundle().apply {
                        putBoolean("ok", true)
                        putString("events_json", gson.toJson(buildEventRows()))
                    }
                }
                "calendar_list_sources" -> {
                    val sources = database.calendarSourceDao().getAll().map { source ->
                        mapOf(
                            "source_id" to source.source_id,
                            "display_name" to source.display_name,
                            "account_name" to source.account_name,
                            "source_type" to source.source_type,
                            "color_argb" to source.color_argb,
                            "enable_reminder" to source.enable_reminder,
                            "visible" to source.visible,
                            "resource_version" to source.resource_version,
                            "updated_at" to source.updated_at,
                        )
                    }
                    Bundle().apply {
                        putBoolean("ok", true)
                        putString("sources_json", gson.toJson(sources))
                    }
                }
                "calendar_update_source" -> {
                    val sourceId = input.getString("source_id")?.trim().orEmpty()
                    val displayName = when {
                        input.containsKey("display_name_b64") -> decodeUtf8Base64(
                            input,
                            "display_name_b64",
                            maxLength = 40,
                            allowEmpty = false,
                        )
                        else -> input.getString("display_name")?.trim().orEmpty().take(40)
                    }
                    val expectedVersion = input.getInt("expected_version", -1)
                    if (sourceId.isBlank() || displayName.isBlank() || expectedVersion < 1 || !input.containsKey("color_argb")) {
                        failure("invalid_source_update")
                    } else {
                        val current = database.calendarSourceDao().getById(sourceId)
                        if (current == null) {
                            failure("not_found")
                        } else if (current.resource_version != expectedVersion) {
                            failure("conflict")
                        } else {
                            val now = service.currentLogicalTime() ?: System.currentTimeMillis()
                            val changed = database.calendarSourceDao().updatePresentation(
                                sourceId = sourceId,
                                displayName = displayName,
                                colorArgb = input.getInt("color_argb"),
                                expectedVersion = expectedVersion,
                                now = now,
                            )
                            if (changed != 1) failure("conflict") else Bundle().apply {
                                putBoolean("ok", true)
                                putString("source_id", sourceId)
                                putInt("resource_version", expectedVersion + 1)
                            }
                        }
                    }
                }
                "calendar_create_event" -> {
                    val operationId = input.getString("operation_id")
                        ?: throw IllegalArgumentException("missing_operation_id")
                    val receipt = service.createEvent(
                        CreateEventRequest(
                            title = decodeUtf8Base64(
                                input,
                                "title_b64",
                                maxLength = 4_000,
                                allowEmpty = false,
                            ),
                            startTime = input.getLong("start_time"),
                            endTime = input.getLong("end_time"),
                            location = decodeUtf8Base64(
                                input,
                                "location_b64",
                                maxLength = 16_000,
                                allowEmpty = true,
                            ),
                            description = decodeUtf8Base64(
                                input,
                                "description_b64",
                                maxLength = 64_000,
                                allowEmpty = true,
                            ),
                            recurrenceRule = input.getString("recurrence_rule") ?: "",
                            timeZone = input.getString("time_zone")
                                ?: java.util.TimeZone.getDefault().id.ifBlank { "UTC" },
                            calendarName = input.getString("calendar_name") ?: "Personal",
                            attendeeEmails = input.getString("attendees").orEmpty().split(',').map { it.trim() }.filter { it.isNotBlank() },
                            conferenceUrl = when {
                                input.containsKey("conference_url_b64") -> decodeUtf8Base64(
                                    input,
                                    "conference_url_b64",
                                    maxLength = 4_000,
                                    allowEmpty = true,
                                )
                                else -> input.getString("conference_url") ?: ""
                            },
                            rsvpStatus = input.getString("rsvp_status") ?: "none",
                            reminderMinutes = input.getString("reminders").orEmpty().split(',').mapNotNull { it.trim().toIntOrNull() }.ifEmpty { listOf(10) },
                            sourceApp = "agent_capability",
                        ), operationId, "structured_capability"
                    )
                    receiptBundle(receipt)
                }
                "calendar_update_event" -> {
                    val handle = input.getString("handle")
                        ?: throw IllegalArgumentException("missing_handle")
                    val operationId = input.getString("operation_id")
                        ?: throw IllegalArgumentException("missing_operation_id")
                    if (!input.containsKey("expected_version")) {
                        failure("missing_expected_version")
                    } else {
                        val current = service.queryEvent(handle)
                        if (current == null) {
                            failure("not_found")
                        } else {
                            // Preserve the caller's optimistic version across a
                            // retry. The domain operation fingerprint then
                            // remains identical even after the first attempt
                            // has already committed version N+1.
                            val expected = current.copy(
                                resource_version = input.getInt("expected_version")
                            )
                            receiptBundle(service.updateEvent(
                                event = expected,
                                title = decodeUtf8Base64(
                                    input,
                                    "title_b64",
                                    maxLength = 4_000,
                                    allowEmpty = false,
                                ),
                                startTime = input.getLong("start_time"),
                                endTime = input.getLong("end_time"),
                                location = decodeUtf8Base64(
                                    input,
                                    "location_b64",
                                    maxLength = 16_000,
                                    allowEmpty = true,
                                ),
                                description = decodeUtf8Base64(
                                    input,
                                    "description_b64",
                                    maxLength = 64_000,
                                    allowEmpty = true,
                                ),
                                recurrenceRule = input.getString("recurrence_rule") ?: "",
                                timeZone = input.getString("time_zone") ?: current.time_zone,
                                calendarName = input.getString("calendar_name") ?: current.calendar_name,
                                attendeeEmails = input.getString("attendees")?.split(',')?.map { it.trim() }?.filter { it.isNotBlank() },
                                conferenceUrl = when {
                                    input.containsKey("conference_url_b64") -> decodeUtf8Base64(
                                        input,
                                        "conference_url_b64",
                                        maxLength = 4_000,
                                        allowEmpty = true,
                                    )
                                    else -> input.getString("conference_url") ?: current.conference_url
                                },
                                rsvpStatus = input.getString("rsvp_status") ?: current.rsvp_status,
                                reminderMinutes = input.getString("reminders")?.split(',')?.mapNotNull { it.trim().toIntOrNull() },
                                operationId = operationId,
                                actor = "structured_capability",
                                editScope = if (input.getString("edit_scope") == "instance") {
                                    RecurringEditScope.INSTANCE
                                } else RecurringEditScope.SERIES,
                            ))
                        }
                    }
                }
                "calendar_cancel_event" -> {
                    val handle = input.getString("handle")
                        ?: throw IllegalArgumentException("missing_handle")
                    val operationId = input.getString("operation_id")
                        ?: throw IllegalArgumentException("missing_operation_id")
                    if (!input.containsKey("expected_version")) {
                        failure("missing_expected_version")
                    } else {
                        receiptBundle(service.cancelEvent(
                            handle,
                            input.getInt("expected_version"),
                            operationId,
                            "structured_capability",
                        ))
                    }
                }
                "calendar_outbox_status" -> {
                    val operationId = input.getString("operation_id")
                        ?: throw IllegalArgumentException("missing_operation_id")
                    val row = database.calendarOutboxDao().get(operationId)
                    if (row == null) failure("not_found") else Bundle().apply {
                        putBoolean("ok", true)
                        putString("operation_id", row.operation_id)
                        putString("delivery_status", row.status)
                        putInt("attempts", row.attempts)
                        putString("last_error", row.last_error)
                        putLong("delivered_at", row.delivered_at)
                    }
                }
                "calendar_reset_status" -> {
                    val episode = database.appRuntimeStateDao().getByKey("episode_id")
                    Bundle().apply {
                        putBoolean("ok", episode != null)
                        putString("episode_id", episode?.value ?: "")
                        if (episode == null) putString("error", "not_initialized")
                    }
                }
                else -> failure("unknown_method")
            }
        } catch (e: Exception) {
            failure(e.message ?: e.javaClass.simpleName)
        }
        val result = if (method == "calendar_reset_status") {
            rawResult
        } else {
            val episodeAfter = database.appRuntimeStateDao().getByKey("episode_id")?.value
            if (
                episodeAfter.isNullOrBlank() || episodeAfter != episodeBefore ||
                (expectedEpisode != null && episodeAfter != expectedEpisode)
            ) {
                failure("capability_episode_changed")
            } else {
                rawResult
            }.apply { putString("episode_id", episodeAfter ?: "") }
        }
        result.withJsonEnvelope()
    }

    private suspend fun buildEventRows(): List<Map<String, Any?>> = database.withTransaction {
        val handlesByRawId = database.scopedHandleDao().getAll()
            .filter { it.handle_type == "event" }
            .associateBy { it.raw_id }
        database.eventDao().getAll().map { event ->
            mapOf(
                "handle" to (handlesByRawId[event.event_id]?.handle ?: ""),
                "event_id" to event.event_id,
                "identifier" to event.identifier,
                "type" to event.event_type,
                "title" to event.title,
                "start_time" to event.start_time,
                "end_time" to event.end_time,
                "is_all_day" to event.is_all_day,
                "location" to event.location,
                "location_detail" to mapOf(
                    "location" to event.location,
                    "longitude" to event.location_longitude,
                    "latitude" to event.location_latitude,
                ),
                "description" to event.description,
                "recurrence_rule" to event.recurrence_rule,
                "excluded_dates" to parseLongList(event.excluded_dates),
                "series_id" to event.series_id,
                "series_role" to event.series_role,
                "original_instance_start" to event.original_instance_start,
                "conference_url" to event.conference_url,
                "rsvp_status" to event.rsvp_status,
                "time_zone" to event.time_zone,
                "calendar_name" to event.calendar_name,
                "attendees" to event.attendees,
                "reminders" to event.reminders,
                "reminder_time" to parseReminderList(event.reminders),
                "status" to event.status,
                "temporal_state" to event.temporal_state,
                "sync_state" to event.sync_state,
                "status_reason" to event.status_reason,
                "resource_version" to event.resource_version,
                "source_app" to event.source_app,
                "source_reference" to event.source_reference,
                "updated_at" to event.updated_at,
            )
        }
    }

    private fun parseLongList(value: String): List<Long> = value
        .split(',')
        .mapNotNull { it.trim().toLongOrNull() }

    private fun parseReminderList(value: String): List<Int> = value
        .split(',')
        .mapNotNull { it.trim().toIntOrNull() }

    /** Strict canonical base64 -> UTF-8 for ADB content-call free text. */
    private fun decodeUtf8Base64(
        input: Bundle,
        key: String,
        maxLength: Int,
        allowEmpty: Boolean,
    ): String {
        val encoded = input.getString(key)
            ?: throw IllegalArgumentException("missing_or_invalid_$key")
        if (encoded.length > maxLength * 6 + 16) {
            throw IllegalArgumentException("missing_or_invalid_$key")
        }
        val bytes = try {
            Base64.decode(encoded, Base64.NO_WRAP)
        } catch (_: IllegalArgumentException) {
            throw IllegalArgumentException("missing_or_invalid_$key")
        }
        if (Base64.encodeToString(bytes, Base64.NO_WRAP) != encoded) {
            throw IllegalArgumentException("missing_or_invalid_$key")
        }
        val decoded = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: Exception) {
            throw IllegalArgumentException("missing_or_invalid_$key")
        }
        if (decoded.length > maxLength || (!allowEmpty && decoded.isBlank())) {
            throw IllegalArgumentException("missing_or_invalid_$key")
        }
        return decoded
    }

    private fun Bundle.withJsonEnvelope(): Bundle = apply {
        val envelope = JSONObject()
        keySet().filter { it != "result_json" }.sorted().forEach { key ->
            envelope.put(key, get(key) ?: JSONObject.NULL)
        }
        clear()
        putString("result_json", envelope.toString())
    }

    private fun receiptBundle(receipt: com.dynamicworld.calendar.domain.CalendarOperationReceipt): Bundle = Bundle().apply {
        putBoolean("ok", receipt.status == "succeeded")
        putString("status", receipt.status)
        putString("operation_id", receipt.operationId)
        putString("event_id", receipt.eventId)
        putString("handle", receipt.handle)
        putInt("before_version", receipt.beforeVersion)
        putInt("after_version", receipt.afterVersion)
        putBoolean("duplicate", receipt.duplicate)
        putString("error", receipt.error)
        putBoolean("system_readback_verified", receipt.systemReadbackVerified)
        putString("system_sync_error", receipt.systemSyncError)
        putString("receipt_json", gson.toJson(receipt))
    }

    private fun failure(error: String): Bundle = Bundle().apply {
        putBoolean("ok", false)
        putString("status", "rejected")
        putString("error", error)
    }

    override fun getType(uri: Uri): String = when (matcher.match(uri)) {
        EVENTS -> "vnd.android.cursor.dir/vnd.$AUTHORITY.events"
        OPERATIONS -> "vnd.android.cursor.dir/vnd.$AUTHORITY.operations"
        else -> "application/octet-stream"
    }
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<String>?): Int = 0
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int = 0
}
