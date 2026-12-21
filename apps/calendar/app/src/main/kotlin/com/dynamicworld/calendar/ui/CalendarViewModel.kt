package com.dynamicworld.calendar.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.dynamicworld.calendar.database.CalendarDatabase
import com.dynamicworld.calendar.database.entities.AppRuntimeState
import com.dynamicworld.calendar.database.entities.Event
import com.dynamicworld.calendar.database.entities.CalendarSource
import com.dynamicworld.calendar.domain.CalendarDomainService
import com.dynamicworld.calendar.domain.CalendarOperationReceipt
import com.dynamicworld.calendar.domain.CreateCalendarRequest
import com.dynamicworld.calendar.domain.CreateEventRequest
import com.dynamicworld.calendar.domain.RecurringEditScope
import com.dynamicworld.calendar.system.CalendarEventMerge
import com.dynamicworld.calendar.system.SystemCalendarRepository
import com.dynamicworld.systemstate.AndroidSystemState
import com.dynamicworld.systemstate.AndroidSystemStateReader
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.UUID

class CalendarViewModel(
    application: Application,
    private val database: CalendarDatabase
) : AndroidViewModel(application) {
    private val _events = MutableStateFlow<List<Event>>(emptyList())
    val events: StateFlow<List<Event>> = _events.asStateFlow()
    private var roomEvents: List<Event> = emptyList()
    private var externalEvents: List<Event> = emptyList()
    private val systemCalendarRepository = SystemCalendarRepository(application.applicationContext)
    private var externalCalendarObserver: AutoCloseable? = null
    private var externalRefreshGeneration: Long = 0L
    val sources: StateFlow<List<CalendarSource>> = database.calendarSourceDao().observeAll()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    private val systemStateReader = AndroidSystemStateReader(application).start()
    val systemState: StateFlow<AndroidSystemState> = systemStateReader.state
    val worldNow: StateFlow<Long> = database.appRuntimeStateDao().observeByKey("logical_time_ms")
        .map { it?.value?.toLongOrNull()?.takeIf { value -> value > 0L } ?: 0L }
        .stateIn(viewModelScope, SharingStarted.Eagerly, 0L)

    /** UI preferences persisted in app_runtime_state so RESET restores defaults. */
    val defaultView: StateFlow<String> = database.appRuntimeStateDao().observeByKey(PREF_DEFAULT_VIEW)
        .map { it?.value?.takeIf { v -> v in SUPPORTED_VIEWS } ?: "schedule" }
        .stateIn(viewModelScope, SharingStarted.Eagerly, "schedule")
    val weekStartSunday: StateFlow<Boolean> = database.appRuntimeStateDao().observeByKey(PREF_WEEK_START)
        .map { it?.value == "sunday" }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)
    val defaultReminderMinutes: StateFlow<Int> = database.appRuntimeStateDao().observeByKey(PREF_DEFAULT_REMINDER)
        .map { it?.value?.toIntOrNull() ?: 10 }
        .stateIn(viewModelScope, SharingStarted.Eagerly, 10)

    fun setPreference(key: String, value: String) {
        viewModelScope.launch {
            val now = worldNow.value.takeIf { it > 0L } ?: System.currentTimeMillis()
            database.appRuntimeStateDao().insert(AppRuntimeState(key, value, now))
        }
    }

    private val domainService = CalendarDomainService(application.applicationContext, database)

    init {
        loadEvents()
        externalCalendarObserver = systemCalendarRepository.observeExternalEvents {
            refreshExternalEvents()
        }
        viewModelScope.launch {
            worldNow.filter { it > 0L }.distinctUntilChanged().collect { logicalNow ->
                refreshExternalEvents(logicalNow)
            }
        }
        viewModelScope.launch {
            val logicalNow = worldNow.filter { it > 0L }.first()
            domainService.reconcileTime(now = logicalNow)
        }
    }

    override fun onCleared() {
        externalCalendarObserver?.close()
        super.onCleared()
        systemStateReader.close()
    }

    private fun loadEvents() {
        viewModelScope.launch {
            database.eventDao().getAllFlow().collect { eventList ->
                roomEvents = eventList
                publishEvents()
            }
        }
    }

    private fun refreshExternalEvents(
        nowMillis: Long? = worldNow.value.takeIf { it > 0L },
    ) {
        if (nowMillis == null) return
        val generation = ++externalRefreshGeneration
        viewModelScope.launch {
            val observed = systemCalendarRepository.readExternalEvents(nowMillis = nowMillis)
            if (generation == externalRefreshGeneration) {
                externalEvents = observed
                publishEvents()
            }
        }
    }

    private fun publishEvents() {
        _events.value = CalendarEventMerge.merge(roomEvents, externalEvents)
    }

    suspend fun resolveEventHandle(handle: String): Event? {
        // Try scoped handle first
        val scopedHandle = database.scopedHandleDao().getByHandle(handle)
        val roomEvent = if (scopedHandle != null) {
            database.eventDao().getByEventId(scopedHandle.raw_id)
        } else {
            // Fallback: try as raw event_id
            database.eventDao().getByEventId(handle)
        }
        return roomEvent ?: _events.value.firstOrNull {
            CalendarEventMerge.matchesAnyId(it, listOf(handle))
        }
    }

    suspend fun createEvent(
        title: String,
        startTime: Long,
        endTime: Long,
        location: String = "",
        description: String = "",
        recurrenceRule: String = "",
        timeZone: String = "UTC",
        calendarName: String = "Personal",
        attendeeEmails: List<String> = emptyList(),
        reminderMinutes: List<Int> = listOf(10),
        conferenceUrl: String = "",
        rsvpStatus: String = "none",
        isAllDay: Boolean = false,
        eventType: String = "NORMAL",
        excludedDates: List<Long> = emptyList(),
        sourceApp: String = "manual",
        sourceReference: String = "",
    ): CalendarOperationReceipt {
        val operationId = "gui_create_${UUID.randomUUID()}"
        return domainService.createEvent(
            CreateEventRequest(
                title = title,
                startTime = startTime,
                endTime = endTime,
                location = location,
                description = description,
                recurrenceRule = recurrenceRule,
                timeZone = timeZone,
                calendarName = calendarName,
                attendeeEmails = attendeeEmails,
                reminderMinutes = reminderMinutes,
                conferenceUrl = conferenceUrl,
                rsvpStatus = rsvpStatus,
                isAllDay = isAllDay,
                eventType = eventType,
                excludedDates = excludedDates,
                sourceApp = sourceApp,
                sourceReference = sourceReference,
            ),
            operationId = operationId,
            actor = "gui",
        )
    }

    suspend fun checkConflict(startTime: Long, endTime: Long): List<Event> {
        return _events.value.filter {
            it.status != "cancelled" && it.start_time < endTime && it.end_time > startTime
        }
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
        eventType: String? = null,
        excludedDates: List<Long>? = null,
        editScope: RecurringEditScope = RecurringEditScope.SERIES,
    ): CalendarOperationReceipt {
        return domainService.updateEvent(
            event = event,
            title = title,
            startTime = startTime,
            endTime = endTime,
            location = location,
            description = description,
            recurrenceRule = recurrenceRule,
            timeZone = timeZone,
            calendarName = calendarName,
            attendeeEmails = attendeeEmails,
            reminderMinutes = reminderMinutes,
            conferenceUrl = conferenceUrl,
            rsvpStatus = rsvpStatus,
            isAllDay = isAllDay,
            eventType = eventType,
            excludedDates = excludedDates,
            operationId = "gui_update_${UUID.randomUUID()}",
            actor = "gui",
            editScope = editScope,
        )
    }

    /** Removes a single occurrence of a recurring series via excluded_dates. */
    suspend fun deleteEventOccurrence(event: Event): CalendarOperationReceipt {
        val excluded = event.excluded_dates.split(',')
            .mapNotNull { it.trim().toLongOrNull() } + event.start_time
        return updateEvent(
            event = event,
            title = event.title,
            startTime = event.start_time,
            endTime = event.end_time,
            location = event.location,
            description = event.description,
            recurrenceRule = event.recurrence_rule,
            excludedDates = excluded.distinct(),
        )
    }

    suspend fun deleteEvent(event: Event): CalendarOperationReceipt {
        return domainService.cancelEvent(
            event.event_id, event.resource_version, "gui_cancel_${UUID.randomUUID()}", "gui")
    }

    suspend fun respondToEvent(event: Event, status: String): CalendarOperationReceipt {
        return domainService.updateEvent(
            event = event,
            title = event.title,
            startTime = event.start_time,
            endTime = event.end_time,
            location = event.location,
            description = event.description,
            recurrenceRule = event.recurrence_rule,
            timeZone = event.time_zone,
            calendarName = event.calendar_name,
            attendeeEmails = event.attendees.split(',').map { it.trim() }.filter { it.isNotBlank() },
            reminderMinutes = event.reminders.split(',').mapNotNull { it.trim().toIntOrNull() },
            conferenceUrl = event.conference_url,
            rsvpStatus = status,
            operationId = "gui_rsvp_${UUID.randomUUID()}",
            actor = "gui_rsvp",
        )
    }

    fun reconcileTime(now: Long = worldNow.value) {
        viewModelScope.launch { domainService.reconcileTime(now = now) }
    }

    fun toggleSourceVisibility(sourceId: String) {
        viewModelScope.launch {
            val now = worldNow.value.takeIf { it > 0L } ?: System.currentTimeMillis()
            database.calendarSourceDao().toggleVisibility(sourceId, now)
        }
    }

    /** Source presentation edits go through the same domain write path as the
     * set_calendar_config tool so audit/operation ledgers stay complete. */
    fun updateSourceConfig(sourceId: String, displayName: String, colorArgb: Int, enableReminder: Boolean) {
        val normalizedName = displayName.trim().take(40)
        if (normalizedName.isBlank()) return
        viewModelScope.launch {
            val source = database.calendarSourceDao().getById(sourceId) ?: return@launch
            domainService.setCalendarConfig(
                sourceId = sourceId,
                colorArgb = colorArgb,
                displayName = normalizedName,
                enableReminder = enableReminder,
                expectedVersion = source.resource_version,
                operationId = "gui_source_${UUID.randomUUID()}",
                actor = "gui",
            )
        }
    }

    /** Creates a local calendar source via the create_calendar domain path. */
    fun createCalendarSource(name: String, displayName: String, colorArgb: Int) {
        if (name.isBlank()) return
        viewModelScope.launch {
            domainService.createCalendar(
                CreateCalendarRequest(
                    name = name.trim().take(60),
                    displayName = displayName.trim().take(40),
                    type = "LOCAL",
                    colorArgb = colorArgb,
                    enableReminder = true,
                ),
                operationId = "gui_create_calendar_${UUID.randomUUID()}",
                actor = "gui",
            )
        }
    }

    companion object {
        const val PREF_DEFAULT_VIEW = "pref_default_view"
        const val PREF_WEEK_START = "pref_week_start"
        const val PREF_DEFAULT_REMINDER = "pref_default_reminder"
        val SUPPORTED_VIEWS = setOf("schedule", "day", "week", "month")
    }
}
