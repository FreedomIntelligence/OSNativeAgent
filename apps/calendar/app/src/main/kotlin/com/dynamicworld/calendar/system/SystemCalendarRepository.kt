package com.dynamicworld.calendar.system

import android.Manifest
import android.content.ContentProviderOperation
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.BaseColumns
import android.provider.CalendarContract
import android.provider.CalendarContract.Attendees
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Reminders
import android.util.Log
import com.dynamicworld.calendar.database.entities.Event
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.util.Locale
import java.util.TimeZone

data class SystemCalendarSyncResult(
    val succeeded: Boolean,
    val eventCount: Int = 0,
    val error: String = "",
)

/**
 * Bridges the Calendar App and Android's public CalendarContract.
 *
 * Room remains the business source of truth for benchmark-owned events. Those
 * rows are mirrored with an opaque [MIRROR_SYNC_PREFIX] marker. Events written
 * through the public Android provider without that marker are projected back
 * into the App as read-only events; they are never imported into Room and are
 * never deleted by a normal mirror refresh.
 */
class SystemCalendarRepository(private val context: Context) {
    private val resolver = context.contentResolver

    suspend fun syncAll(events: List<Event>, episodeId: String): SystemCalendarSyncResult =
        sync(events, episodeId, resetOwnedCalendars = false)

    /**
     * Rebuilds the benchmark-owned Android calendar at an episode boundary.
     *
     * A normal sync deliberately preserves provider rows written by other OS
     * components. RESET has a stronger postcondition: state from an earlier
     * episode must not survive merely because the new episode reuses the same
     * opaque account name. Deleting only calendars with our private account
     * prefix keeps the cleanup scoped to this App while removing both mirror
     * rows and external CalendarContract rows created in a previous episode.
     */
    suspend fun resetAll(events: List<Event>, episodeId: String): SystemCalendarSyncResult =
        sync(events, episodeId, resetOwnedCalendars = true)

    private suspend fun sync(
        events: List<Event>,
        episodeId: String,
        resetOwnedCalendars: Boolean,
    ): SystemCalendarSyncResult = withContext(Dispatchers.IO) {
            if (episodeId.isBlank()) {
                return@withContext SystemCalendarSyncResult(false, error = "missing_episode")
            }
            if (!hasCalendarPermissions()) {
                return@withContext SystemCalendarSyncResult(
                    false,
                    error = "calendar_permission_denied",
                )
            }

            try {
                val accountName = SystemCalendarProjection.accountName(episodeId)
                if (resetOwnedCalendars) deleteOwnedCalendars()
                val calendarId = ensureEpisodeCalendar(accountName)
                val expected = events.map { SystemCalendarProjection.from(it, episodeId) }
                replaceCalendarEvents(
                    calendarId = calendarId,
                    accountName = accountName,
                    events = expected,
                )
                val readback = readCalendarEvents(calendarId, accountName)
                if (!SystemCalendarReadbackVerifier.matches(expected, readback)) {
                    return@withContext SystemCalendarSyncResult(
                        false,
                        eventCount = readback.size,
                        error = "calendar_readback_mismatch",
                    )
                }
                SystemCalendarSyncResult(true, eventCount = readback.size)
            } catch (_: SecurityException) {
                SystemCalendarSyncResult(false, error = "calendar_permission_denied")
            } catch (error: Exception) {
                SystemCalendarSyncResult(
                    false,
                    error = "calendar_provider_${error.javaClass.simpleName}",
                )
            }
        }

    /**
     * Reads events created through Android's public calendar API. App-owned
     * mirror rows are excluded by their opaque sync marker, not by calendar ID:
     * another OS component may legitimately insert into the same local calendar.
     */
    suspend fun readExternalEvents(
        limit: Int = DEFAULT_EXTERNAL_EVENT_LIMIT,
        nowMillis: Long = System.currentTimeMillis(),
    ): List<Event> =
        withContext(Dispatchers.IO) {
            if (limit <= 0 || !hasReadCalendarPermission()) return@withContext emptyList()
            try {
                readExternalCalendarEvents(limit, nowMillis)
            } catch (error: SecurityException) {
                Log.w(TAG, "READ_CALENDAR is required for external calendar events", error)
                emptyList()
            } catch (error: Exception) {
                Log.e(TAG, "Unable to read external calendar events", error)
                emptyList()
            }
        }

    /** Watches provider changes so App UI does not require a process restart. */
    fun observeExternalEvents(onChanged: () -> Unit): AutoCloseable {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) = onChanged()

            override fun onChange(selfChange: Boolean, uri: Uri?) = onChanged()
        }
        return try {
            resolver.registerContentObserver(Events.CONTENT_URI, true, observer)
            AutoCloseable { resolver.unregisterContentObserver(observer) }
        } catch (error: SecurityException) {
            Log.w(TAG, "Calendar observer is waiting for READ_CALENDAR", error)
            AutoCloseable { }
        }
    }

    private fun hasReadCalendarPermission(): Boolean =
        context.checkSelfPermission(Manifest.permission.READ_CALENDAR) ==
            PackageManager.PERMISSION_GRANTED

    private fun hasCalendarPermissions(): Boolean =
        hasReadCalendarPermission() &&
            context.checkSelfPermission(Manifest.permission.WRITE_CALENDAR) ==
            PackageManager.PERMISSION_GRANTED

    private fun readExternalCalendarEvents(limit: Int, nowMillis: Long): List<Event> {
        val calendars = readVisibleCalendars()
        if (calendars.isEmpty()) return emptyList()
        val calendarIds = calendars.keys.sorted()
        val placeholders = calendarIds.joinToString(",") { "?" }
        val projection = arrayOf(
            BaseColumns._ID,
            Events.CALENDAR_ID,
            Events.SYNC_DATA1,
            Events.TITLE,
            Events.DTSTART,
            Events.DTEND,
            Events.DURATION,
            Events.EVENT_LOCATION,
            Events.DESCRIPTION,
            Events.RRULE,
            Events.STATUS,
            Events.EVENT_TIMEZONE,
            Events.ALL_DAY,
            Events.CUSTOM_APP_URI,
            Events.SELF_ATTENDEE_STATUS,
            Events.ORIGINAL_ID,
            Events.ORIGINAL_INSTANCE_TIME,
            Events.DELETED,
        )
        val selection = buildString {
            append("${Events.CALENDAR_ID} IN ($placeholders)")
            append(" AND ${Events.DELETED} = 0")
            append(" AND (${Events.SYNC_DATA1} IS NULL OR ${Events.SYNC_DATA1} NOT LIKE ?)")
        }
        val selectionArgs = calendarIds.map(Long::toString) + "$MIRROR_SYNC_PREFIX%"
        return resolver.query(
            Events.CONTENT_URI,
            projection,
            selection,
            selectionArgs.toTypedArray(),
            "${Events.DTSTART} DESC, ${BaseColumns._ID} DESC",
        )?.use { cursor ->
            val rowId = cursor.getColumnIndexOrThrow(BaseColumns._ID)
            val calendarId = cursor.getColumnIndexOrThrow(Events.CALENDAR_ID)
            val title = cursor.getColumnIndexOrThrow(Events.TITLE)
            val start = cursor.getColumnIndexOrThrow(Events.DTSTART)
            val end = cursor.getColumnIndexOrThrow(Events.DTEND)
            val duration = cursor.getColumnIndexOrThrow(Events.DURATION)
            val location = cursor.getColumnIndexOrThrow(Events.EVENT_LOCATION)
            val description = cursor.getColumnIndexOrThrow(Events.DESCRIPTION)
            val recurrence = cursor.getColumnIndexOrThrow(Events.RRULE)
            val status = cursor.getColumnIndexOrThrow(Events.STATUS)
            val timeZone = cursor.getColumnIndexOrThrow(Events.EVENT_TIMEZONE)
            val allDay = cursor.getColumnIndexOrThrow(Events.ALL_DAY)
            val customUri = cursor.getColumnIndexOrThrow(Events.CUSTOM_APP_URI)
            val selfAttendeeStatus = cursor.getColumnIndexOrThrow(Events.SELF_ATTENDEE_STATUS)
            val originalId = cursor.getColumnIndexOrThrow(Events.ORIGINAL_ID)
            val originalInstanceTime = cursor.getColumnIndexOrThrow(Events.ORIGINAL_INSTANCE_TIME)
            buildList {
                while (cursor.moveToNext() && size < limit) {
                    val id = cursor.getLong(rowId)
                    val calendar = calendars[cursor.getLong(calendarId)] ?: continue
                    add(
                        ExternalCalendarProjection.from(
                            ExternalCalendarEventRow(
                                providerId = id,
                                title = cursor.getString(title).orEmpty(),
                                startTime = cursor.getLong(start),
                                endTime = if (cursor.isNull(end)) null else cursor.getLong(end),
                                duration = cursor.getString(duration).orEmpty(),
                                location = cursor.getString(location).orEmpty(),
                                description = cursor.getString(description).orEmpty(),
                                recurrenceRule = cursor.getString(recurrence).orEmpty(),
                                status = if (cursor.isNull(status)) null else cursor.getInt(status),
                                timeZone = cursor.getString(timeZone).orEmpty(),
                                allDay = cursor.getInt(allDay) != 0,
                                calendarName = calendar.displayName,
                                attendees = readAttendees(id, calendar.accountName),
                                reminderMinutes = readReminders(id),
                                conferenceUrl = cursor.getString(customUri).orEmpty(),
                                selfAttendeeStatus = if (cursor.isNull(selfAttendeeStatus)) {
                                    null
                                } else {
                                    cursor.getInt(selfAttendeeStatus)
                                },
                                originalProviderId = if (cursor.isNull(originalId)) {
                                    null
                                } else {
                                    cursor.getLong(originalId)
                                },
                                originalInstanceStart = if (cursor.isNull(originalInstanceTime)) {
                                    null
                                } else {
                                    cursor.getLong(originalInstanceTime)
                                },
                            ),
                            nowMillis = nowMillis,
                        ),
                    )
                }
            }
        }.orEmpty()
    }

    private fun readVisibleCalendars(): Map<Long, ExternalCalendar> = resolver.query(
        Calendars.CONTENT_URI,
        arrayOf(BaseColumns._ID, Calendars.ACCOUNT_NAME, Calendars.CALENDAR_DISPLAY_NAME),
        "${Calendars.VISIBLE} = 1",
        null,
        BaseColumns._ID,
    )?.use { cursor ->
        val id = cursor.getColumnIndexOrThrow(BaseColumns._ID)
        val accountName = cursor.getColumnIndexOrThrow(Calendars.ACCOUNT_NAME)
        val displayName = cursor.getColumnIndexOrThrow(Calendars.CALENDAR_DISPLAY_NAME)
        buildMap {
            while (cursor.moveToNext()) {
                val calendarId = cursor.getLong(id)
                put(
                    calendarId,
                    ExternalCalendar(
                        accountName = cursor.getString(accountName).orEmpty(),
                        displayName = cursor.getString(displayName).orEmpty()
                            .ifBlank { "Android Calendar" },
                    ),
                )
            }
        }
    }.orEmpty()

    private fun ownedCalendars(): List<OwnedCalendar> {
        val ownedCalendars = mutableListOf<OwnedCalendar>()
        resolver.query(
            Calendars.CONTENT_URI,
            arrayOf(BaseColumns._ID, Calendars.ACCOUNT_NAME),
            "${Calendars.ACCOUNT_TYPE} = ?",
            arrayOf(ACCOUNT_TYPE),
            BaseColumns._ID,
        )?.use { cursor ->
            val idIndex = cursor.getColumnIndexOrThrow(BaseColumns._ID)
            val accountIndex = cursor.getColumnIndexOrThrow(Calendars.ACCOUNT_NAME)
            while (cursor.moveToNext()) {
                val candidate = cursor.getString(accountIndex).orEmpty()
                if (candidate.startsWith(ACCOUNT_PREFIX)) {
                    ownedCalendars += OwnedCalendar(cursor.getLong(idIndex), candidate)
                }
            }
        } ?: error("calendar_provider_unavailable")
        return ownedCalendars
    }

    private fun deleteOwnedCalendars() {
        ownedCalendars().forEach(::deleteCalendar)
    }

    private fun ensureEpisodeCalendar(accountName: String): Long {
        val ownedCalendars = ownedCalendars()

        val current = ownedCalendars.firstOrNull { it.accountName == accountName }
        ownedCalendars
            .filter { it.accountName != accountName || it.id != current?.id }
            .forEach(::deleteCalendar)

        if (current != null) {
            val updated = resolver.update(
                syncAdapterUri(ContentUris.withAppendedId(Calendars.CONTENT_URI, current.id), accountName),
                calendarValues(accountName),
                null,
                null,
            )
            if (updated <= 0) error("calendar_update_failed")
            return current.id
        }

        val inserted = resolver.insert(
            syncAdapterUri(Calendars.CONTENT_URI, accountName),
            calendarValues(accountName),
        ) ?: error("calendar_insert_failed")
        return ContentUris.parseId(inserted)
    }

    private fun deleteCalendar(calendar: OwnedCalendar) {
        val deleted = resolver.delete(
            syncAdapterUri(
                ContentUris.withAppendedId(Calendars.CONTENT_URI, calendar.id),
                calendar.accountName,
            ),
            null,
            null,
        )
        if (deleted <= 0) error("stale_calendar_delete_failed")
    }

    private fun replaceCalendarEvents(
        calendarId: Long,
        accountName: String,
        events: List<SystemCalendarEvent>,
    ) {
        val eventUri = syncAdapterUri(Events.CONTENT_URI, accountName)
        val operations = ArrayList<ContentProviderOperation>(events.size * 4 + 1)
        operations += ContentProviderOperation.newDelete(eventUri)
            .withSelection(
                "${Events.CALENDAR_ID} = ? AND ${Events.SYNC_DATA1} LIKE ?",
                arrayOf(calendarId.toString(), "$MIRROR_SYNC_PREFIX%"),
            )
            .build()
        events.forEach { event ->
            val eventInsertIndex = operations.size
            operations += ContentProviderOperation.newInsert(eventUri)
                .withValues(eventValues(calendarId, event))
                .build()
            event.attendees.forEach { email ->
                operations += ContentProviderOperation.newInsert(
                    syncAdapterUri(Attendees.CONTENT_URI, accountName),
                )
                    .withValueBackReference(Attendees.EVENT_ID, eventInsertIndex)
                    .withValue(Attendees.ATTENDEE_EMAIL, email)
                    .withValue(Attendees.ATTENDEE_TYPE, Attendees.TYPE_REQUIRED)
                    .withValue(Attendees.ATTENDEE_STATUS, Attendees.ATTENDEE_STATUS_INVITED)
                    .withValue(Attendees.ATTENDEE_RELATIONSHIP, Attendees.RELATIONSHIP_ATTENDEE)
                    .build()
            }
            event.reminderMinutes.forEach { minutes ->
                operations += ContentProviderOperation.newInsert(
                    syncAdapterUri(Reminders.CONTENT_URI, accountName),
                )
                    .withValueBackReference(Reminders.EVENT_ID, eventInsertIndex)
                    .withValue(Reminders.MINUTES, minutes)
                    .withValue(Reminders.METHOD, Reminders.METHOD_ALERT)
                    .build()
            }
        }
        resolver.applyBatch(CalendarContract.AUTHORITY, operations)
    }

    private fun readCalendarEvents(calendarId: Long, accountName: String): List<SystemCalendarEvent> {
        val projection = arrayOf(
            BaseColumns._ID,
            Events.SYNC_DATA1,
            Events.TITLE,
            Events.DTSTART,
            Events.DTEND,
            Events.EVENT_LOCATION,
            Events.DESCRIPTION,
            Events.RRULE,
            Events.DURATION,
            Events.SYNC_DATA2,
            Events.SYNC_DATA3,
            Events.STATUS,
            Events.EVENT_TIMEZONE,
            Events.ALL_DAY,
            Events.CUSTOM_APP_URI,
            Events.SELF_ATTENDEE_STATUS,
        )
        return resolver.query(
            Events.CONTENT_URI,
            projection,
            "${Events.CALENDAR_ID} = ? AND ${Events.SYNC_DATA1} LIKE ?",
            arrayOf(calendarId.toString(), "$MIRROR_SYNC_PREFIX%"),
            Events.SYNC_DATA1,
        )?.use { cursor ->
            val rowId = cursor.getColumnIndexOrThrow(BaseColumns._ID)
            val syncId = cursor.getColumnIndexOrThrow(Events.SYNC_DATA1)
            val title = cursor.getColumnIndexOrThrow(Events.TITLE)
            val start = cursor.getColumnIndexOrThrow(Events.DTSTART)
            val end = cursor.getColumnIndexOrThrow(Events.DTEND)
            val location = cursor.getColumnIndexOrThrow(Events.EVENT_LOCATION)
            val description = cursor.getColumnIndexOrThrow(Events.DESCRIPTION)
            val recurrence = cursor.getColumnIndexOrThrow(Events.RRULE)
            val duration = cursor.getColumnIndexOrThrow(Events.DURATION)
            val seriesId = cursor.getColumnIndexOrThrow(Events.SYNC_DATA2)
            val seriesMetadata = cursor.getColumnIndexOrThrow(Events.SYNC_DATA3)
            val status = cursor.getColumnIndexOrThrow(Events.STATUS)
            val timeZone = cursor.getColumnIndexOrThrow(Events.EVENT_TIMEZONE)
            val allDay = cursor.getColumnIndexOrThrow(Events.ALL_DAY)
            val customUri = cursor.getColumnIndexOrThrow(Events.CUSTOM_APP_URI)
            val selfAttendeeStatus = cursor.getColumnIndexOrThrow(Events.SELF_ATTENDEE_STATUS)
            buildList {
                while (cursor.moveToNext()) {
                    add(SystemCalendarEvent(
                        opaqueSyncId = cursor.getString(syncId).orEmpty(),
                        title = cursor.getString(title).orEmpty(),
                        startTime = cursor.getLong(start),
                        endTime = if (cursor.isNull(end)) 0L else cursor.getLong(end),
                        location = cursor.getString(location).orEmpty(),
                        description = cursor.getString(description).orEmpty(),
                        recurrenceRule = cursor.getString(recurrence)?.trim()?.ifBlank { null },
                        duration = cursor.getString(duration).orEmpty(),
                        seriesId = cursor.getString(seriesId).orEmpty(),
                        seriesRole = cursor.getString(seriesMetadata).orEmpty().substringBefore('|').ifBlank { "standalone" },
                        originalInstanceStart = cursor.getString(seriesMetadata).orEmpty()
                            .substringAfter('|', "").toLongOrNull(),
                        cancelled = cursor.getInt(status) == Events.STATUS_CANCELED,
                        timeZone = cursor.getString(timeZone).orEmpty(),
                        allDay = cursor.getInt(allDay) != 0,
                        conferenceUrl = cursor.getString(customUri).orEmpty(),
                        rsvpStatus = when (cursor.getInt(selfAttendeeStatus)) {
                            Attendees.ATTENDEE_STATUS_ACCEPTED -> "accepted"
                            Attendees.ATTENDEE_STATUS_TENTATIVE -> "tentative"
                            Attendees.ATTENDEE_STATUS_DECLINED -> "declined"
                            else -> "none"
                        },
                        attendees = readAttendees(cursor.getLong(rowId), accountName = accountName),
                        reminderMinutes = readReminders(cursor.getLong(rowId)),
                    ))
                }
            }
        } ?: error("calendar_provider_unavailable")
    }

    private fun readAttendees(eventId: Long, accountName: String): List<String> = resolver.query(
        Attendees.CONTENT_URI,
        arrayOf(Attendees.ATTENDEE_EMAIL),
        "${Attendees.EVENT_ID} = ?",
        arrayOf(eventId.toString()),
        Attendees.ATTENDEE_EMAIL,
    )?.use { cursor ->
        val email = cursor.getColumnIndexOrThrow(Attendees.ATTENDEE_EMAIL)
        buildList {
            while (cursor.moveToNext()) cursor.getString(email)?.trim()
                ?.takeIf { it.isNotBlank() && it != accountName && !it.startsWith(ACCOUNT_PREFIX) }
                ?.let(::add)
        }.distinct().sorted()
    }.orEmpty()

    private fun readReminders(eventId: Long): List<Int> = resolver.query(
        Reminders.CONTENT_URI,
        arrayOf(Reminders.MINUTES),
        "${Reminders.EVENT_ID} = ?",
        arrayOf(eventId.toString()),
        Reminders.MINUTES,
    )?.use { cursor ->
        val minutes = cursor.getColumnIndexOrThrow(Reminders.MINUTES)
        buildList {
            while (cursor.moveToNext()) add(cursor.getInt(minutes))
        }.distinct().sorted()
    }.orEmpty()

    private fun calendarValues(accountName: String) = ContentValues().apply {
        put(Calendars.ACCOUNT_NAME, accountName)
        put(Calendars.ACCOUNT_TYPE, ACCOUNT_TYPE)
        put(Calendars.NAME, accountName)
        put(Calendars.CALENDAR_DISPLAY_NAME, CALENDAR_DISPLAY_NAME)
        put(Calendars.CALENDAR_COLOR, CALENDAR_COLOR)
        put(Calendars.CALENDAR_ACCESS_LEVEL, Calendars.CAL_ACCESS_OWNER)
        put(Calendars.OWNER_ACCOUNT, accountName)
        put(Calendars.VISIBLE, 1)
        put(Calendars.SYNC_EVENTS, 1)
        put(Calendars.CALENDAR_TIME_ZONE, TimeZone.getDefault().id)
        put(Calendars.CAN_MODIFY_TIME_ZONE, 1)
        put(Calendars.CAN_ORGANIZER_RESPOND, 0)
    }

    private fun eventValues(calendarId: Long, event: SystemCalendarEvent) = ContentValues().apply {
        put(Events.CALENDAR_ID, calendarId)
        put(Events.TITLE, event.title)
        put(Events.DTSTART, event.startTime)
        put(Events.EVENT_TIMEZONE, event.timeZone)
        put(Events.ALL_DAY, if (event.allDay) 1 else 0)
        put(Events.EVENT_LOCATION, event.location)
        put(Events.DESCRIPTION, event.description)
        put(Events.STATUS, if (event.cancelled) Events.STATUS_CANCELED else Events.STATUS_CONFIRMED)
        put(Events.AVAILABILITY, Events.AVAILABILITY_BUSY)
        put(Events.SYNC_DATA1, event.opaqueSyncId)
        put(Events.SYNC_DATA2, event.seriesId)
        put(Events.SYNC_DATA3, "${event.seriesRole}|${event.originalInstanceStart ?: ""}")
        if (event.conferenceUrl.isNotBlank()) put(Events.CUSTOM_APP_URI, event.conferenceUrl)
        put(Events.SELF_ATTENDEE_STATUS, when (event.rsvpStatus) {
            "accepted" -> Attendees.ATTENDEE_STATUS_ACCEPTED
            "tentative" -> Attendees.ATTENDEE_STATUS_TENTATIVE
            "declined" -> Attendees.ATTENDEE_STATUS_DECLINED
            else -> Attendees.ATTENDEE_STATUS_NONE
        })
        if (event.recurrenceRule == null) {
            put(Events.DTEND, event.endTime)
        } else {
            put(Events.RRULE, event.recurrenceRule)
            put(Events.DURATION, event.duration)
        }
    }

    private fun syncAdapterUri(uri: Uri, accountName: String): Uri = uri.buildUpon()
        .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
        .appendQueryParameter(Calendars.ACCOUNT_NAME, accountName)
        .appendQueryParameter(Calendars.ACCOUNT_TYPE, ACCOUNT_TYPE)
        .build()

    private data class OwnedCalendar(val id: Long, val accountName: String)

    private data class ExternalCalendar(
        val accountName: String,
        val displayName: String,
    )

    companion object {
        internal const val ACCOUNT_PREFIX = "dw_local_"
        internal const val MIRROR_SYNC_PREFIX = "dw_event_"
        internal const val ACCOUNT_TYPE = CalendarContract.ACCOUNT_TYPE_LOCAL
        private const val TAG = "SystemCalendar"
        private const val DEFAULT_EXTERNAL_EVENT_LIMIT = 2_000
        private const val CALENDAR_DISPLAY_NAME = "DynamicWorld Calendar"
        private const val CALENDAR_COLOR = -0x00b59309
    }
}

internal data class ExternalCalendarEventRow(
    val providerId: Long,
    val title: String,
    val startTime: Long,
    val endTime: Long?,
    val duration: String,
    val location: String,
    val description: String,
    val recurrenceRule: String,
    val status: Int?,
    val timeZone: String,
    val allDay: Boolean,
    val calendarName: String,
    val attendees: List<String> = emptyList(),
    val reminderMinutes: List<Int> = emptyList(),
    val conferenceUrl: String = "",
    val selfAttendeeStatus: Int? = null,
    val originalProviderId: Long? = null,
    val originalInstanceStart: Long? = null,
)

/** Pure Android-provider-to-App projection, kept JVM-testable. */
internal object ExternalCalendarProjection {
    fun from(row: ExternalCalendarEventRow, nowMillis: Long): Event {
        val eventId = "android_calendar_${row.providerId}"
        val recurrenceRule = row.recurrenceRule.trim().removePrefix("RRULE:").trim()
        val defaultDuration = if (row.allDay) DAY_MILLIS else HOUR_MILLIS
        val endTime = row.endTime
            ?.takeIf { it > row.startTime }
            ?: durationMillis(row.duration)?.let { row.startTime + it }
            ?: (row.startTime + defaultDuration)
        val cancelled = row.status == Events.STATUS_CANCELED
        val seriesId = when {
            row.originalProviderId != null -> "android_calendar_${row.originalProviderId}"
            recurrenceRule.isNotBlank() -> eventId
            else -> ""
        }
        val seriesRole = when {
            row.originalProviderId != null -> "exception"
            recurrenceRule.isNotBlank() -> "master"
            else -> "standalone"
        }
        return Event(
            event_id = eventId,
            title = row.title.ifBlank { "Untitled event" },
            start_time = row.startTime,
            end_time = endTime.coerceAtLeast(row.startTime + 1L),
            location = row.location,
            description = row.description,
            recurrence_rule = recurrenceRule,
            is_all_day = row.allDay,
            identifier = "android-calendar:${row.providerId}",
            event_type = "NORMAL",
            series_id = seriesId,
            series_role = seriesRole,
            original_instance_start = row.originalInstanceStart,
            time_zone = row.timeZone.ifBlank { TimeZone.getDefault().id.ifBlank { "UTC" } },
            calendar_name = row.calendarName.ifBlank { "Android Calendar" },
            attendees = row.attendees.distinct().sorted().joinToString(","),
            conference_url = row.conferenceUrl,
            rsvp_status = when (row.selfAttendeeStatus) {
                Attendees.ATTENDEE_STATUS_ACCEPTED -> "accepted"
                Attendees.ATTENDEE_STATUS_TENTATIVE -> "tentative"
                Attendees.ATTENDEE_STATUS_DECLINED -> "declined"
                else -> "none"
            },
            reminders = row.reminderMinutes.filter { it >= 0 }.distinct().sorted().joinToString(","),
            source_app = "android_calendar",
            source_reference = "calendar_contract:${row.providerId}",
            status = if (cancelled) "cancelled" else "confirmed",
            temporal_state = when {
                cancelled -> "cancelled"
                nowMillis < row.startTime -> "upcoming"
                nowMillis >= endTime -> "completed"
                else -> "in_progress"
            },
            sync_state = "synced",
            created_at = nowMillis,
            updated_at = nowMillis,
        )
    }

    private fun durationMillis(value: String): Long? {
        val match = DURATION_PATTERN.matchEntire(value.trim().uppercase(Locale.ROOT)) ?: return null
        val sign = if (match.groupValues[1] == "-") -1L else 1L
        val weeks = match.groupValues[2].toLongOrNull() ?: 0L
        val days = match.groupValues[3].toLongOrNull() ?: 0L
        val hours = match.groupValues[4].toLongOrNull() ?: 0L
        val minutes = match.groupValues[5].toLongOrNull() ?: 0L
        val seconds = match.groupValues[6].toLongOrNull() ?: 0L
        val millis = (((weeks * 7L + days) * 24L + hours) * 60L + minutes) * 60_000L +
            seconds * 1_000L
        return (sign * millis).takeIf { it > 0L }
    }

    private const val HOUR_MILLIS = 3_600_000L
    private const val DAY_MILLIS = 86_400_000L
    private val DURATION_PATTERN = Regex(
        "^([+-])?P(?:(\\d+)W)?(?:(\\d+)D)?(?:T)?(?:(\\d+)H)?(?:(\\d+)M)?(?:(\\d+)S)?$",
    )
}

/** Identity helpers for the combined Room + Android provider read model. */
internal object CalendarEventMerge {
    fun merge(roomEvents: List<Event>, externalEvents: List<Event>): List<Event> {
        val byId = LinkedHashMap<String, Event>(roomEvents.size + externalEvents.size)
        externalEvents.forEach { byId[it.event_id] = it }
        // If an ID ever collides, the mutable Room object remains authoritative.
        roomEvents.forEach { byId[it.event_id] = it }
        return byId.values.sortedWith(compareBy<Event> { it.start_time }.thenBy { it.event_id })
    }

    fun isExternal(event: Event): Boolean =
        event.source_app == "android_calendar" &&
            event.source_reference.startsWith("calendar_contract:")

    fun matchesAnyId(event: Event, ids: Collection<String>): Boolean {
        if (ids.isEmpty()) return true
        val providerId = event.source_reference
            .takeIf { isExternal(event) }
            ?.substringAfter("calendar_contract:", "")
        return ids.any { requested ->
            requested == event.event_id ||
                requested == event.identifier ||
                (event.series_id.isNotBlank() && requested == event.series_id) ||
                (providerId?.isNotBlank() == true && requested == providerId)
        }
    }
}

internal data class SystemCalendarEvent(
    val opaqueSyncId: String,
    val title: String,
    val startTime: Long,
    val endTime: Long,
    val location: String,
    val description: String,
    val recurrenceRule: String?,
    val duration: String,
    val seriesId: String = "",
    val seriesRole: String = "standalone",
    val originalInstanceStart: Long? = null,
    val conferenceUrl: String = "",
    val rsvpStatus: String = "none",
    val cancelled: Boolean,
    val timeZone: String,
    val attendees: List<String>,
    val reminderMinutes: List<Int>,
    val allDay: Boolean = false,
)

/** Exact enough to prove that the public Android projection has settled. */
internal object SystemCalendarReadbackVerifier {
    fun matches(
        expected: List<SystemCalendarEvent>,
        actual: List<SystemCalendarEvent>,
    ): Boolean {
        if (expected.size != actual.size) return false
        val expectedById = expected.associateBy { it.opaqueSyncId }
        val actualById = actual.associateBy { it.opaqueSyncId }
        if (expectedById.size != expected.size || actualById.size != actual.size) return false
        if (expectedById.keys != actualById.keys) return false
        return expectedById.all { (id, wanted) ->
            val observed = actualById.getValue(id)
            wanted.title == observed.title &&
                wanted.startTime == observed.startTime &&
                wanted.location == observed.location &&
                wanted.description == observed.description &&
                wanted.cancelled == observed.cancelled &&
                wanted.timeZone == observed.timeZone &&
                wanted.allDay == observed.allDay &&
                wanted.attendees == observed.attendees &&
                wanted.reminderMinutes == observed.reminderMinutes &&
                if (wanted.recurrenceRule == null) {
                    observed.recurrenceRule == null && wanted.endTime == observed.endTime
                } else {
                wanted.recurrenceRule == observed.recurrenceRule &&
                        wanted.duration == observed.duration &&
                        wanted.seriesId == observed.seriesId &&
                        wanted.seriesRole == observed.seriesRole &&
                        wanted.originalInstanceStart == observed.originalInstanceStart
                        && wanted.conferenceUrl == observed.conferenceUrl &&
                        wanted.rsvpStatus == observed.rsvpStatus
                }
        }
    }
}

/** Pure projection kept separate so identity/privacy behavior is unit-testable. */
internal object SystemCalendarProjection {
    fun accountName(episodeId: String): String =
        SystemCalendarRepository.ACCOUNT_PREFIX + digest("episode\u0000$episodeId").take(24)

    fun from(event: Event, episodeId: String): SystemCalendarEvent {
        val durationSeconds = ((event.end_time - event.start_time).coerceAtLeast(1L) + 999L) / 1000L
        val zone = runCatching { java.time.ZoneId.of(event.time_zone) }.getOrElse { java.time.ZoneId.systemDefault() }
        val firstDate = java.time.Instant.ofEpochMilli(event.start_time).atZone(zone).toLocalDate()
        val lastExclusiveDate = java.time.Instant.ofEpochMilli(event.end_time).atZone(zone).toLocalDate()
        val days = java.time.temporal.ChronoUnit.DAYS.between(firstDate, lastExclusiveDate).coerceAtLeast(1L)
        return SystemCalendarEvent(
            opaqueSyncId = SystemCalendarRepository.MIRROR_SYNC_PREFIX +
                digest("episode\u0000$episodeId\u0000event\u0000${event.event_id}").take(32),
            title = event.title,
            startTime = if (event.is_all_day) firstDate.atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli() else event.start_time,
            endTime = if (event.is_all_day) firstDate.plusDays(days).atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli() else event.end_time,
            location = event.location,
            description = event.description,
            recurrenceRule = event.recurrence_rule.trim()
                .removePrefix("RRULE:")
                .trim()
                .ifBlank { null },
            duration = if (event.is_all_day) "P${days}D" else "P${durationSeconds}S",
            seriesId = event.series_id,
            seriesRole = event.series_role,
            originalInstanceStart = event.original_instance_start,
            conferenceUrl = event.conference_url,
            rsvpStatus = event.rsvp_status,
            cancelled = event.status == "cancelled",
            timeZone = if (event.is_all_day) "UTC" else event.time_zone,
            allDay = event.is_all_day,
            attendees = event.attendees.split(',').map { it.trim() }.filter { it.isNotBlank() }.distinct().sorted(),
            // CalendarContract cannot represent delayed (negative) reminders;
            // they stay App-local and are dropped from the system mirror.
            reminderMinutes = event.reminders.split(',').mapNotNull { it.trim().toIntOrNull() }
                .filter { it >= 0 }.distinct().sorted(),
        )
    }

    private fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
}
