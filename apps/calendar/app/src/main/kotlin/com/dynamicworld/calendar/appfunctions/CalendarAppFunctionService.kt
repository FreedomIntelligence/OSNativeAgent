package com.dynamicworld.calendar.appfunctions

import android.app.appfunctions.AppFunctionException
import android.app.appfunctions.AppFunctionService
import android.app.appfunctions.ExecuteAppFunctionRequest
import android.app.appfunctions.ExecuteAppFunctionResponse
import android.app.appsearch.GenericDocument
import android.content.pm.SigningInfo
import android.os.CancellationSignal
import android.os.OutcomeReceiver
import android.util.Log
import com.dynamicworld.calendar.database.CalendarDatabase
import com.dynamicworld.calendar.database.entities.CalendarOperationRecord
import com.dynamicworld.calendar.database.entities.CalendarSource
import com.dynamicworld.calendar.database.entities.Event
import com.dynamicworld.calendar.domain.CalendarDomainService
import com.dynamicworld.calendar.domain.CalendarOperationReceipt
import com.dynamicworld.calendar.domain.CreateCalendarRequest
import com.dynamicworld.calendar.domain.CreateEventRequest
import com.dynamicworld.calendar.domain.RecurrenceExpander
import com.dynamicworld.calendar.domain.RecurringEditScope
import com.dynamicworld.calendar.system.CalendarEventMerge
import com.dynamicworld.calendar.system.SystemCalendarRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.TimeZone

/**
 * Calendar capability provider reached only through Android's app_function
 * service. The evaluator receiver/provider is deliberately not reused.
 *
 * The exposed surface mirrors HarmonyOS calendarManager shapes: events carry
 * identifier/type/isAllDay/reminderTime/excludedDates, queries accept
 * byId/byTime/byTitle filters with key selection, recurring events expand to
 * instances, and calendar sources expose account type plus config.
 */
class CalendarAppFunctionService : AppFunctionService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onExecuteFunction(
        request: ExecuteAppFunctionRequest,
        callingPackage: String,
        callingPackageSigningInfo: SigningInfo,
        cancellationSignal: CancellationSignal,
        callback: OutcomeReceiver<ExecuteAppFunctionResponse, AppFunctionException>,
    ) {
        Log.i(TAG, "dispatch function=${request.functionIdentifier} caller=$callingPackage")
        if (cancellationSignal.isCanceled) {
            callback.onError(appError(AppFunctionException.ERROR_CANCELLED, "cancelled before dispatch"))
            return
        }
        scope.launch {
            try {
                val result = when (request.functionIdentifier) {
                    QUERY_EVENTS -> queryEvents(request.parameters)
                    QUERY_EVENT_INSTANCES -> queryEventInstances(request.parameters)
                    GET_CALENDARS -> getCalendars()
                    CREATE_EVENT -> createEvent(request, callingPackage, cancellationSignal)
                    UPDATE_EVENT -> updateEvent(request, callingPackage, cancellationSignal)
                    DELETE_EVENT -> deleteEvent(request, callingPackage, cancellationSignal)
                    CREATE_CALENDAR -> createCalendar(request, cancellationSignal)
                    SET_CALENDAR_CONFIG -> setCalendarConfig(request, cancellationSignal)
                    GET_OPERATION -> getOperation(request.parameters)
                    else -> throw FunctionError(
                        AppFunctionException.ERROR_FUNCTION_NOT_FOUND,
                        "unknown function ${request.functionIdentifier}",
                    )
                }
                callback.onResult(ExecuteAppFunctionResponse(result))
            } catch (error: FunctionError) {
                callback.onError(appError(error.code, error.message.orEmpty()))
            } catch (error: IllegalArgumentException) {
                callback.onError(appError(AppFunctionException.ERROR_INVALID_ARGUMENT, error.message.orEmpty()))
            } catch (error: Exception) {
                callback.onError(
                    appError(
                        AppFunctionException.ERROR_APP_UNKNOWN_ERROR,
                        error.message ?: error.javaClass.simpleName,
                    ),
                )
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun queryEvents(parameters: GenericDocument): GenericDocument {
        val filter = parameters.getPropertyDocument("filter")
        val ids = filter?.optionalStringList("ids").orEmpty()
        val title = filter?.optionalString("title", 300)?.takeIf { it.isNotBlank() }
        val start = filter?.optionalLong("start_time")
            ?: parameters.optionalLong("start_time") ?: Long.MIN_VALUE
        val end = filter?.optionalLong("end_time")
            ?: parameters.optionalLong("end_time") ?: Long.MAX_VALUE
        require(end > start) { "end_time must be greater than start_time" }
        val keys = parameters.optionalStringList("keys").toSet().takeIf { it.isNotEmpty() }
        val events = readableEvents()
            .asSequence()
            .filter { it.status != "cancelled" }
            .filter { CalendarEventMerge.matchesAnyId(it, ids) }
            .filter { title == null || it.title == title }
            .filter { it.start_time < end && it.end_time > start }
            .take(MAX_RESULTS + 1)
            .toList()
        require(events.size <= MAX_RESULTS) { "query result exceeds $MAX_RESULTS events" }
        return resultBuilder("calendar_query_result")
            .setPropertyLong("count", events.size.toLong())
            .setPropertyDocument("events", *events.map { eventDocument(it, keys) }.toTypedArray())
            .build()
    }

    private suspend fun queryEventInstances(parameters: GenericDocument): GenericDocument {
        val start = parameters.requiredLong("start_time")
        val end = parameters.requiredLong("end_time")
        require(end > start) { "end_time must be greater than start_time" }
        val ids = parameters.optionalStringList("event_ids")
        val keys = parameters.optionalStringList("keys").toSet().takeIf { it.isNotEmpty() }
        val events = readableEvents()
            .filter { it.status != "cancelled" }
        val exceptionsBySeries = events
            .filter { it.series_role == "exception" }
            .groupBy { it.series_id }
        fun matchesIds(event: Event): Boolean = CalendarEventMerge.matchesAnyId(event, ids)
        val instances = ArrayList<Triple<Event, Long, Long>>()
        events
            .filter { it.series_role != "exception" && matchesIds(it) }
            .forEach { event ->
                val replaced = exceptionsBySeries[event.series_id.ifBlank { event.event_id }]
                    ?.mapNotNull { it.original_instance_start }
                    ?.toSet()
                    .orEmpty()
                RecurrenceExpander.expand(event, start, end, replaced).forEach { instanceStart ->
                    instances += Triple(
                        event,
                        instanceStart,
                        RecurrenceExpander.instanceEnd(event, instanceStart),
                    )
                }
            }
        events
            .filter { it.series_role == "exception" && matchesIds(it) }
            .filter { it.start_time < end && it.end_time > start }
            .forEach { instances += Triple(it, it.start_time, it.end_time) }
        instances.sortBy { it.second }
        require(instances.size <= MAX_RESULTS) { "query result exceeds $MAX_RESULTS instances" }
        return resultBuilder("calendar_instance_query_result")
            .setPropertyLong("count", instances.size.toLong())
            .setPropertyDocument(
                "instances",
                *instances
                    .map { (event, instanceStart, instanceEnd) ->
                        eventDocument(event, keys, instanceStart, instanceEnd)
                    }
                    .toTypedArray(),
            )
            .build()
    }

    private suspend fun getCalendars(): GenericDocument {
        val sources = CalendarDatabase.getDatabase(applicationContext)
            .calendarSourceDao()
            .getAll()
        return resultBuilder("calendar_list_result")
            .setPropertyLong("count", sources.size.toLong())
            .setPropertyDocument("calendars", *sources.map(::calendarDocument).toTypedArray())
            .build()
    }

    private suspend fun createEvent(
        request: ExecuteAppFunctionRequest,
        callingPackage: String,
        cancellationSignal: CancellationSignal,
    ): GenericDocument {
        val actionId = requiredActionId(request, callingPackage, cancellationSignal)
        val parameters = request.parameters
        val service = domainService()
        val isAllDay = parameters.optionalBoolean("is_all_day") ?: false
        val eventZone = parameters.optionalString("time_zone", 100).ifBlank { TimeZone.getDefault().id.ifBlank { "UTC" } }
        val suppliedEnd = parameters.requiredLong("end_time")
        // Once this call enters the idempotent domain transaction, cancellation
        // cannot turn a committed effect into a reported retryable failure.
        val receipt = service.createEvent(
            CreateEventRequest(
                title = parameters.requiredString("title", 300),
                startTime = parameters.requiredLong("start_time"),
                endTime = if (isAllDay) com.dynamicworld.calendar.domain.CalendarEditorPolicy.v1AllDayEnd(suppliedEnd, suppliedEnd, eventZone) else suppliedEnd,
                location = parameters.optionalString("location", 1_000),
                locationLongitude = parameters.optionalDouble("longitude"),
                locationLatitude = parameters.optionalDouble("latitude"),
                description = parameters.optionalString("description", 4_000),
                recurrenceRule = parameters.optionalString("recurrence_rule", 500),
                timeZone = eventZone,
                calendarName = parameters.optionalString("calendar_name", 200).ifBlank { "Personal" },
                attendeeEmails = parameters.optionalStringList("attendee"),
                reminderMinutes = parameters.optionalLongList("reminder_time")
                    .map { it.toInt() }
                    .ifEmpty { listOf(10) },
                isAllDay = isAllDay,
                identifier = parameters.optionalString("identifier", 500),
                eventType = parameters.optionalString("type", 20).ifBlank { "NORMAL" },
                excludedDates = parameters.optionalLongList("excluded_dates"),
                sourceApp = "osnative_agent",
                sourceReference = actionId,
            ),
            operationId = actionId,
            actor = "android_appfunctions",
        )
        return receiptDocument(receipt)
    }

    private suspend fun updateEvent(
        request: ExecuteAppFunctionRequest,
        callingPackage: String,
        cancellationSignal: CancellationSignal,
    ): GenericDocument {
        val actionId = requiredActionId(request, callingPackage, cancellationSignal)
        val parameters = request.parameters
        val service = domainService()
        val handleOrId = parameters.requiredString("event_id", 200)
        val current = service.queryEvent(handleOrId)
            ?: throw FunctionError(AppFunctionException.ERROR_INVALID_ARGUMENT, "event not found")
        // Preserve the caller's optimistic version across a retry. The domain
        // operation fingerprint then remains identical even after the first
        // attempt has already committed version N+1.
        val expected = current.copy(
            resource_version = parameters.optionalLong("expected_version")?.toInt()
                ?: current.resource_version,
        )
        val resolvedAllDay = parameters.optionalBoolean("is_all_day") ?: current.is_all_day
        val eventZone = parameters.optionalString("time_zone", 100).ifBlank { current.time_zone }
        val suppliedEnd = parameters.optionalLong("end_time")
        val receipt = service.updateEvent(
            event = expected,
            title = if ("title" in parameters.propertyNames) {
                parameters.requiredString("title", 300)
            } else {
                current.title
            },
            startTime = parameters.optionalLong("start_time") ?: current.start_time,
            endTime = if (resolvedAllDay) com.dynamicworld.calendar.domain.CalendarEditorPolicy.v1AllDayEnd(suppliedEnd, current.end_time, eventZone) else suppliedEnd ?: current.end_time,
            location = parameters.optionalString("location", 1_000).ifBlank {
                if ("location" in parameters.propertyNames) "" else current.location
            },
            description = parameters.optionalString("description", 4_000).ifBlank {
                if ("description" in parameters.propertyNames) "" else current.description
            },
            recurrenceRule = if ("recurrence_rule" in parameters.propertyNames) {
                parameters.optionalString("recurrence_rule", 500)
            } else {
                current.recurrence_rule
            },
            timeZone = parameters.optionalString("time_zone", 100).takeIf { it.isNotBlank() },
            calendarName = parameters.optionalString("calendar_name", 200).takeIf { it.isNotBlank() },
            attendeeEmails = if ("attendee" in parameters.propertyNames) {
                parameters.optionalStringList("attendee")
            } else {
                null
            },
            reminderMinutes = if ("reminder_time" in parameters.propertyNames) {
                parameters.optionalLongList("reminder_time").map { it.toInt() }
            } else {
                null
            },
            isAllDay = parameters.optionalBoolean("is_all_day"),
            identifier = parameters.optionalString("identifier", 500).takeIf {
                "identifier" in parameters.propertyNames
            },
            eventType = parameters.optionalString("type", 20).takeIf { it.isNotBlank() },
            locationLongitude = parameters.optionalDouble("longitude"),
            locationLatitude = parameters.optionalDouble("latitude"),
            excludedDates = if ("excluded_dates" in parameters.propertyNames) {
                parameters.optionalLongList("excluded_dates")
            } else {
                null
            },
            operationId = actionId,
            actor = "android_appfunctions",
            editScope = if (parameters.optionalString("edit_scope", 20) == "instance") {
                RecurringEditScope.INSTANCE
            } else {
                RecurringEditScope.SERIES
            },
        )
        return receiptDocument(receipt)
    }

    private suspend fun deleteEvent(
        request: ExecuteAppFunctionRequest,
        callingPackage: String,
        cancellationSignal: CancellationSignal,
    ): GenericDocument {
        val actionId = requiredActionId(request, callingPackage, cancellationSignal)
        val parameters = request.parameters
        val service = domainService()
        val handleOrId = parameters.requiredString("event_id", 200)
        val current = service.queryEvent(handleOrId)
            ?: throw FunctionError(AppFunctionException.ERROR_INVALID_ARGUMENT, "event not found")
        // Deletion keeps the confirmed/cancelled state machine: the event is
        // cancelled in place instead of being hard-deleted.
        val receipt = service.cancelEvent(
            handleOrEventId = handleOrId,
            expectedVersion = parameters.optionalLong("expected_version")?.toInt()
                ?: current.resource_version,
            operationId = actionId,
            actor = "android_appfunctions",
        )
        return receiptDocument(receipt)
    }

    private suspend fun createCalendar(
        request: ExecuteAppFunctionRequest,
        cancellationSignal: CancellationSignal,
    ): GenericDocument {
        val actionId = requiredActionId(request, cancellationSignal)
        val parameters = request.parameters
        val receipt = domainService().createCalendar(
            CreateCalendarRequest(
                name = parameters.requiredString("name", 200),
                displayName = parameters.optionalString("display_name", 200),
                type = parameters.optionalString("type", 20).ifBlank { "LOCAL" },
                colorArgb = parameters.optionalLong("color")?.toInt(),
                enableReminder = parameters.optionalBoolean("enable_reminder") ?: true,
            ),
            operationId = actionId,
            actor = "android_appfunctions",
        )
        return receiptDocument(receipt)
    }

    private suspend fun setCalendarConfig(
        request: ExecuteAppFunctionRequest,
        cancellationSignal: CancellationSignal,
    ): GenericDocument {
        val actionId = requiredActionId(request, cancellationSignal)
        val parameters = request.parameters
        val receipt = domainService().setCalendarConfig(
            sourceId = parameters.requiredString("source_id", 200),
            colorArgb = parameters.optionalLong("color")?.toInt(),
            displayName = parameters.optionalString("display_name", 200).takeIf {
                "display_name" in parameters.propertyNames
            },
            enableReminder = parameters.optionalBoolean("enable_reminder"),
            expectedVersion = parameters.optionalLong("expected_version")?.toInt(),
            operationId = actionId,
            actor = "android_appfunctions",
        )
        return receiptDocument(receipt)
    }

    private suspend fun getOperation(parameters: GenericDocument): GenericDocument {
        val operationId = parameters.requiredString("operation_id", 100)
        require(ACTION_ID_PATTERN.matches(operationId)) { "invalid operation_id" }
        val record = CalendarDatabase.getDatabase(applicationContext)
            .calendarOperationDao()
            .get(operationId)
        return resultBuilder("calendar_operation_status")
            .setPropertyString("operation_id", operationId)
            .setPropertyBoolean("found", record != null)
            .apply { record?.let { addOperationRecord(it) } }
            .build()
    }

    private fun GenericDocument.Builder<*>.addOperationRecord(record: CalendarOperationRecord) {
        setPropertyString("operation_type", record.operation_type)
        setPropertyString("event_id", record.event_id)
        setPropertyString("status", record.status)
        setPropertyLong("before_version", record.before_version.toLong())
        setPropertyLong("after_version", record.after_version.toLong())
        setPropertyLong("committed_at", record.timestamp)
    }

    private fun requiredActionId(
        request: ExecuteAppFunctionRequest,
        cancellationSignal: CancellationSignal,
    ): String = requiredActionId(request, "", cancellationSignal)

    // The action id is generated by the OS runtime before AppFunctionManager
    // dispatch. A model-supplied id is never trusted.
    private fun requiredActionId(
        request: ExecuteAppFunctionRequest,
        callingPackage: String,
        cancellationSignal: CancellationSignal,
    ): String {
        val agentActionId = request.extras.getString(EXTRA_ACTION_ID)
            ?.takeIf(ACTION_ID_PATTERN::matches)
        // `cmd app_function` cannot populate ExecuteAppFunctionRequest.extras.
        // On the accepted stock API 37 image its provider callback reports an
        // empty callingPackage (older builds may report com.android.shell).
        // The host OS facade may therefore put the same runtime-generated id in
        // a declared parameter only on those system-command paths. Ordinary
        // apps arrive with their package name and cannot self-authorize it.
        val shellActionId = if (callingPackage in SYSTEM_COMMAND_CALLERS) {
            request.parameters.optionalString("operation_id", 100)
                .takeIf(ACTION_ID_PATTERN::matches)
        } else {
            null
        }
        val actionId = agentActionId ?: shellActionId
            ?: throw FunctionError(AppFunctionException.ERROR_INVALID_ARGUMENT, "missing OS-Native action id")
        if (cancellationSignal.isCanceled) {
            throw FunctionError(AppFunctionException.ERROR_CANCELLED, "cancelled before mutation")
        }
        return actionId
    }

    private fun receiptDocument(receipt: CalendarOperationReceipt): GenericDocument {
        if (receipt.status != "succeeded") {
            throw FunctionError(
                AppFunctionException.ERROR_INVALID_ARGUMENT,
                "operation ${receipt.operationId} was rejected: ${receipt.error.ifBlank { receipt.status }}",
            )
        }
        return resultBuilder("calendar_operation_result")
            .setPropertyString("operation_id", receipt.operationId)
            .setPropertyString("operation_type", receipt.operationType)
            .setPropertyString("event_id", receipt.eventId)
            .setPropertyString("handle", receipt.handle)
            .setPropertyString("status", receipt.status)
            .setPropertyBoolean("duplicate", receipt.duplicate)
            .setPropertyLong("before_version", receipt.beforeVersion.toLong())
            .setPropertyLong("after_version", receipt.afterVersion.toLong())
            .setPropertyBoolean("system_readback_verified", receipt.systemReadbackVerified)
            .setPropertyString("system_sync_error", receipt.systemSyncError)
            .setPropertyString("error", receipt.error)
            .build()
    }

    private suspend fun domainService() = CalendarDomainService(
        applicationContext,
        CalendarDatabase.getDatabase(applicationContext),
    )

    /**
     * Read functions expose one coherent device calendar view. Mutating
     * functions remain Room/domain operations; provider-originated events are
     * deliberately read-only in this first system contract.
     */
    private suspend fun readableEvents(): List<Event> {
        val database = CalendarDatabase.getDatabase(applicationContext)
        val roomEvents = database.eventDao().getAll()
        val externalEvents = SystemCalendarRepository(applicationContext).readExternalEvents()
        return CalendarEventMerge.merge(roomEvents, externalEvents)
    }

    private fun eventDocument(
        event: Event,
        keys: Set<String>? = null,
        instanceStart: Long? = null,
        instanceEnd: Long? = null,
    ): GenericDocument {
        val documentId = if (instanceStart != null) {
            "${event.event_id}@$instanceStart"
        } else {
            event.event_id
        }
        val builder = GenericDocument.Builder<GenericDocument.Builder<*>>(
            "calendar", documentId, EVENT_SCHEMA)
        fun wanted(key: String) = keys == null || key in keys
        if (wanted("event_id")) builder.setPropertyString("event_id", event.event_id)
        if (wanted("identifier")) builder.setPropertyString("identifier", event.identifier)
        if (wanted("type")) builder.setPropertyString("type", event.event_type)
        if (wanted("title")) builder.setPropertyString("title", event.title)
        if (wanted("start_time")) builder.setPropertyLong("start_time", event.start_time)
        if (wanted("end_time")) builder.setPropertyLong("end_time", event.end_time)
        if (wanted("is_all_day")) builder.setPropertyBoolean("is_all_day", event.is_all_day)
        if (wanted("location")) builder.setPropertyDocument("location", locationDocument(event))
        if (wanted("description")) builder.setPropertyString("description", event.description)
        if (wanted("status")) builder.setPropertyString("status", event.status)
        if (wanted("time_zone")) builder.setPropertyString("time_zone", event.time_zone)
        if (wanted("calendar_name")) builder.setPropertyString("calendar_name", event.calendar_name)
        if (wanted("attendee")) {
            builder.setPropertyString("attendee", *parseList(event.attendees).toTypedArray())
        }
        if (wanted("reminder_time")) {
            builder.setPropertyLong("reminder_time", *parseLongs(event.reminders).toLongArray())
        }
        if (wanted("recurrence_rule")) builder.setPropertyString("recurrence_rule", event.recurrence_rule)
        if (wanted("excluded_dates")) {
            builder.setPropertyLong("excluded_dates", *parseLongs(event.excluded_dates).toLongArray())
        }
        if (wanted("resource_version")) {
            builder.setPropertyLong("resource_version", event.resource_version.toLong())
        }
        if (instanceStart != null && instanceEnd != null) {
            builder.setPropertyLong("instance_start_time", instanceStart)
            builder.setPropertyLong("instance_end_time", instanceEnd)
        }
        return builder.build()
    }

    private fun locationDocument(event: Event): GenericDocument =
        GenericDocument.Builder<GenericDocument.Builder<*>>(
            "calendar", "${event.event_id}_location", "osnative.calendar.location.v1")
            .setPropertyString("location", event.location)
            .apply {
                event.location_longitude?.let { setPropertyDouble("longitude", it) }
                event.location_latitude?.let { setPropertyDouble("latitude", it) }
            }
            .build()

    private fun calendarDocument(source: CalendarSource): GenericDocument =
        GenericDocument.Builder<GenericDocument.Builder<*>>(
            "calendar", source.source_id, "osnative.calendar.calendar.v1")
            .setPropertyString("source_id", source.source_id)
            .setPropertyString("name", source.account_name)
            .setPropertyString("display_name", source.display_name)
            .setPropertyString("type", source.source_type)
            .setPropertyLong("color", source.color_argb.toLong())
            .setPropertyBoolean("enable_reminder", source.enable_reminder)
            .setPropertyBoolean("visible", source.visible)
            .setPropertyLong("resource_version", source.resource_version.toLong())
            .build()

    private fun parseList(value: String): List<String> = value
        .split(',')
        .map { it.trim() }
        .filter { it.isNotBlank() }

    private fun parseLongs(value: String): List<Long> = value
        .split(',')
        .mapNotNull { it.trim().toLongOrNull() }

    private fun resultBuilder(schema: String): GenericDocument.Builder<*> =
        GenericDocument.Builder<GenericDocument.Builder<*>>("osnative", "result", schema)

    private fun GenericDocument.requiredString(name: String, limit: Int): String {
        require(name in propertyNames) { "missing $name" }
        return getPropertyString(name).orEmpty().trim().also {
            require(it.isNotEmpty()) { "$name must not be blank" }
            require(it.length <= limit) { "$name is too long" }
        }
    }

    private fun GenericDocument.optionalString(name: String, limit: Int): String =
        if (name !in propertyNames) "" else getPropertyString(name).orEmpty().trim().also {
            require(it.length <= limit) { "$name is too long" }
        }

    private fun GenericDocument.requiredLong(name: String): Long {
        require(name in propertyNames) { "missing $name" }
        require(getProperty(name) is LongArray) { "$name must be an integer Unix epoch millisecond value" }
        return getPropertyLong(name)
    }

    private fun GenericDocument.optionalLong(name: String): Long? =
        if (name in propertyNames) {
            require(getProperty(name) is LongArray) { "$name must be an integer Unix epoch millisecond value" }
            getPropertyLong(name)
        } else {
            null
        }

    private fun GenericDocument.optionalDouble(name: String): Double? =
        if (name in propertyNames) {
            require(getProperty(name) is DoubleArray) { "$name must be a number" }
            getPropertyDouble(name)
        } else {
            null
        }

    private fun GenericDocument.optionalBoolean(name: String): Boolean? =
        if (name in propertyNames) {
            require(getProperty(name) is BooleanArray) { "$name must be a boolean" }
            getPropertyBoolean(name)
        } else {
            null
        }

    private fun GenericDocument.optionalStringList(name: String): List<String> =
        (getProperty(name) as? Array<*>)?.filterIsInstance<String>().orEmpty()

    private fun GenericDocument.optionalLongList(name: String): List<Long> =
        (getProperty(name) as? LongArray)?.toList().orEmpty()

    private fun appError(code: Int, message: String) = AppFunctionException(code, message.take(1_000))

    private class FunctionError(val code: Int, message: String) : Exception(message)

    companion object {
        const val QUERY_EVENTS = "osnative.calendar.query_events.v1"
        const val QUERY_EVENT_INSTANCES = "osnative.calendar.query_event_instances.v1"
        const val GET_CALENDARS = "osnative.calendar.get_calendars.v1"
        const val CREATE_EVENT = "osnative.calendar.create_event.v1"
        const val UPDATE_EVENT = "osnative.calendar.update_event.v1"
        const val DELETE_EVENT = "osnative.calendar.delete_event.v1"
        const val CREATE_CALENDAR = "osnative.calendar.create_calendar.v1"
        const val SET_CALENDAR_CONFIG = "osnative.calendar.set_calendar_config.v1"
        const val GET_OPERATION = "osnative.calendar.get_operation.v1"
        const val EXTRA_ACTION_ID = "osnative.action_id"
        private const val SHELL_PACKAGE = "com.android.shell"
        private const val TAG = "CalendarAppFunction"
        private val SYSTEM_COMMAND_CALLERS = setOf("", SHELL_PACKAGE)
        private const val EVENT_SCHEMA = "osnative.calendar.event.v1"
        private const val MAX_RESULTS = 100
        private val ACTION_ID_PATTERN = Regex("action-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    }
}
