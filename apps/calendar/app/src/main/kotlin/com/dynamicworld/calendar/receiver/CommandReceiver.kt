package com.dynamicworld.calendar.receiver

import android.app.Activity
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Base64
import android.util.Log
import androidx.room.withTransaction
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import com.dynamicworld.calendar.database.CalendarDatabase
import com.dynamicworld.calendar.database.entities.*
import com.dynamicworld.calendar.domain.CalendarDomainService
import com.dynamicworld.calendar.domain.CreateEventRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.TimeZone
import java.util.concurrent.Executors

data class TaskSeed(
    @SerializedName("taskId") val taskId: String,
    @SerializedName("episodeId") val episodeId: String,
    @SerializedName("initialState") val initialState: InitialState,
    @SerializedName("scenarioTimeMs") val scenarioTimeMs: Long = 0L,
)

data class InitialState(
    @SerializedName("events") val events: List<EventData>? = null
)

data class EventData(
    @SerializedName("event_id") val eventId: String,
    @SerializedName("title") val title: String,
    @SerializedName("start_time") val startTime: Long,
    @SerializedName("end_time") val endTime: Long,
    @SerializedName("location") val location: String? = null,
    @SerializedName(value = "location_longitude", alternate = ["longitude"])
    val locationLongitude: Double? = null,
    @SerializedName(value = "location_latitude", alternate = ["latitude"])
    val locationLatitude: Double? = null,
    @SerializedName("description") val description: String? = null,
    @SerializedName("recurrence_rule") val recurrenceRule: String? = null,
    @SerializedName("series_id") val seriesId: String? = null,
    @SerializedName("series_role") val seriesRole: String? = null,
    @SerializedName("original_instance_start") val originalInstanceStart: Long? = null,
    @SerializedName("time_zone") val timeZone: String? = null,
    @SerializedName("calendar_name") val calendarName: String? = null,
    @SerializedName("attendees") val attendees: List<String>? = null,
    @SerializedName("conference_url") val conferenceUrl: String? = null,
    @SerializedName("rsvp_status") val rsvpStatus: String? = null,
    @SerializedName("reminders") val reminders: List<Int>? = null,
    @SerializedName("source_app") val sourceApp: String? = null,
    @SerializedName("source_reference") val sourceReference: String? = null,
    @SerializedName("status") val status: String? = null,
    @SerializedName("status_reason") val statusReason: String? = null,
)

data class CreateEventArgs(
    @SerializedName("title") val title: String,
    @SerializedName("start_time") val startTime: Long,
    @SerializedName("end_time") val endTime: Long,
    @SerializedName("location") val location: String? = null,
    @SerializedName("longitude") val locationLongitude: Double? = null,
    @SerializedName("latitude") val locationLatitude: Double? = null,
    @SerializedName("description") val description: String? = null,
    @SerializedName("recurrence_rule") val recurrenceRule: String? = null,
    @SerializedName("time_zone") val timeZone: String? = null,
    @SerializedName("calendar_name") val calendarName: String? = null,
    @SerializedName("attendees") val attendees: List<String>? = null,
    @SerializedName("conference_url") val conferenceUrl: String? = null,
    @SerializedName("rsvp_status") val rsvpStatus: String? = null,
    @SerializedName("reminders") val reminders: List<Int>? = null,
    @SerializedName("source_app") val sourceApp: String? = null,
    @SerializedName("source_reference") val sourceReference: String? = null
)

data class CheckConflictArgs(
    @SerializedName("start_time") val startTime: Long,
    @SerializedName("end_time") val endTime: Long
)

class CommandReceiver : BroadcastReceiver() {
    private val gson = Gson()

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        Log.d("CalendarReceiver", "Received action: $action")

        when {
            action.endsWith(".RESET") -> handleReset(context, intent)
            action.endsWith(".TIME_ADVANCE") -> handleTimeAdvance(context, intent)
            action.endsWith(".APP_FUNCTION") -> handleAppFunction(context, intent)
            action.endsWith(".QUERY_STATE") -> handleQueryState(context)
        }
    }

    private fun launchAsync(action: String, block: suspend () -> Unit) {
        val pendingResult = goAsync()
        receiverScope.launch {
            try {
                block()
                pendingResult.setResultCode(Activity.RESULT_OK)
                pendingResult.setResultData("calendar_command_applied")
            } catch (e: Exception) {
                Log.e("CalendarReceiver", "$action failed", e)
                pendingResult.setResultCode(Activity.RESULT_CANCELED)
                pendingResult.setResultData("calendar_command_rejected:${e::class.java.simpleName}")
            } finally {
                pendingResult.finish()
            }
        }
    }

    private fun handleReset(context: Context, intent: Intent) {
        (context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)?.cancelAll()
        val taskSeedB64 = intent.getStringExtra("task_seed_b64")
        if (taskSeedB64 == null) {
            Log.e("CalendarReceiver", "Missing task_seed_b64")
            resultCode = Activity.RESULT_CANCELED
            resultData = "calendar_reset_missing_payload"
            return
        }

        try {
            val taskSeedJson = String(Base64.decode(taskSeedB64, Base64.DEFAULT), Charsets.UTF_8)
            Log.d("CalendarReceiver", "Task seed JSON: $taskSeedJson")
            val taskSeed = gson.fromJson(taskSeedJson, TaskSeed::class.java)

            launchAsync("RESET") {
                val db = CalendarDatabase.getDatabase(context)
                val now = taskSeed.scenarioTimeMs.takeIf { it > 0L }
                    ?: throw IllegalArgumentException("missing scenarioTimeMs")

                db.withTransaction {
                    // Clear and rebuild the complete episode state atomically.
                    db.eventDao().deleteAll()
                    db.scopedHandleDao().deleteAll()
                    db.auditEventDao().deleteAll()
                    db.appRuntimeStateDao().deleteAll()
                    db.calendarOperationDao().deleteAll()
                    db.calendarOutboxDao().deleteAll()
                    db.calendarSourceDao().deleteAll()

                    db.appRuntimeStateDao().insert(
                        AppRuntimeState(key = "episode_id", value = taskSeed.episodeId, updated_at = now)
                    )
                    db.appRuntimeStateDao().insert(
                        AppRuntimeState(key = "task_id", value = taskSeed.taskId, updated_at = now)
                    )
                    db.appRuntimeStateDao().insert(
                        AppRuntimeState(
                            key = "reset_generation",
                            value = System.currentTimeMillis().toString(),
                            updated_at = now,
                        )
                    )
                    db.appRuntimeStateDao().insert(
                        AppRuntimeState(
                            key = "last_sync_at",
                            value = now.toString(),
                            updated_at = now,
                        )
                    )
                    db.appRuntimeStateDao().insert(
                        AppRuntimeState(key = "logical_time_ms", value = now.toString(), updated_at = now)
                    )

                    // A source remains subscribed even when the merged episode
                    // currently has no event from it, matching real calendar
                    // account/source settings instead of deriving fake rows
                    // only from whatever happens to be visible today.
                    val sourceRows = (listOf("manual", "sms", "ticketbooking") +
                        taskSeed.initialState.events.orEmpty().map { it.sourceApp.orEmpty() })
                        .map { CalendarSourceCatalog.idFor(it) }
                        .distinct()
                        .map { CalendarSourceCatalog.defaultFor(it, now) }
                    sourceRows.forEach { db.calendarSourceDao().upsert(it) }

                    taskSeed.initialState.events?.forEachIndexed { index, eventData ->
                        val event = Event(
                            event_id = eventData.eventId,
                            title = eventData.title,
                            start_time = eventData.startTime,
                            end_time = eventData.endTime,
                            location = eventData.location ?: "",
                            location_longitude = eventData.locationLongitude,
                            location_latitude = eventData.locationLatitude,
                            description = eventData.description ?: "",
                            recurrence_rule = eventData.recurrenceRule ?: "",
                            series_id = eventData.seriesId.orEmpty().ifBlank {
                                eventData.eventId.takeIf { eventData.recurrenceRule?.isNotBlank() == true }.orEmpty()
                            },
                            series_role = eventData.seriesRole.orEmpty().ifBlank {
                                if (eventData.recurrenceRule?.isNotBlank() == true) "master" else "standalone"
                            },
                            original_instance_start = eventData.originalInstanceStart,
                            time_zone = eventData.timeZone ?: TimeZone.getDefault().id.ifBlank { "UTC" },
                            calendar_name = eventData.calendarName ?: "Personal",
                            attendees = eventData.attendees.orEmpty().joinToString(","),
                            conference_url = eventData.conferenceUrl.orEmpty(),
                            rsvp_status = eventData.rsvpStatus.orEmpty().ifBlank { "none" },
                            reminders = eventData.reminders.orEmpty().ifEmpty { listOf(10) }.joinToString(","),
                            source_app = eventData.sourceApp ?: "manual",
                            source_reference = eventData.sourceReference ?: "",
                            status = eventData.status ?: "confirmed",
                            status_reason = eventData.statusReason ?: "",
                            created_at = now,
                            updated_at = now,
                        )
                        db.eventDao().insert(event)

                        val handle = "event_handle_${index + 1}"
                        db.scopedHandleDao().insert(
                            ScopedHandle(
                                handle = handle,
                                raw_id = eventData.eventId,
                                handle_type = "event",
                                created_at = now,
                            )
                        )
                    }
                }

                val service = CalendarDomainService(context.applicationContext, db)
                service.reconcileTime(now = now, emitNotifications = false)
                val mirror = service.resetSystemCalendar()
                if (!mirror.succeeded) {
                    Log.w("CalendarReceiver", "CalendarContract mirror unavailable: ${mirror.error}")
                }

                Log.d("CalendarReceiver", "Reset completed successfully")
            }
        } catch (e: Exception) {
            Log.e("CalendarReceiver", "Reset failed", e)
            resultCode = Activity.RESULT_CANCELED
            resultData = "calendar_reset_rejected:${e::class.java.simpleName}"
        }
    }

    private fun handleTimeAdvance(context: Context, intent: Intent) {
        val target = intent.getLongExtra("scenario_time_ms", 0L)
        if (target <= 0L) {
            Log.e("CalendarReceiver", "Missing scenario_time_ms")
            return
        }
        launchAsync("TIME_ADVANCE") {
            val db = CalendarDatabase.getDatabase(context)
            val current = db.appRuntimeStateDao().getByKey("logical_time_ms")?.value?.toLongOrNull() ?: 0L
            if (target >= current) {
                db.appRuntimeStateDao().insert(
                    AppRuntimeState("logical_time_ms", target.toString(), target)
                )
                CalendarDomainService(context.applicationContext, db).reconcileTime(now = target)
            }
        }
    }

    private fun handleAppFunction(context: Context, intent: Intent) {
        val functionName = intent.getStringExtra("function_name") ?: return
        val argsJson = intent.getStringExtra("args_b64")?.let { b64 ->
            String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8)
        } ?: intent.getStringExtra("args") ?: "{}"

        Log.d("CalendarReceiver", "App function: $functionName, args: $argsJson")

        when (functionName) {
            "CREATE_EVENT" -> handleCreateEvent(context, argsJson, intent.getStringExtra("operation_id"))
            "CHECK_CONFLICT" -> handleCheckConflict(context, argsJson)
        }
    }

    private fun handleCreateEvent(context: Context, argsJson: String, suppliedOperationId: String?) {
        launchAsync("CREATE_EVENT") {
            try {
                val args = gson.fromJson(argsJson, CreateEventArgs::class.java)
                val db = CalendarDatabase.getDatabase(context)
                val operationId = suppliedOperationId ?: "receiver_create_${argsJson.hashCode()}"
                val receipt = CalendarDomainService(context, db).createEvent(
                    CreateEventRequest(
                        title = args.title,
                        startTime = args.startTime,
                        endTime = args.endTime,
                        location = args.location ?: "",
                        locationLongitude = args.locationLongitude,
                        locationLatitude = args.locationLatitude,
                        description = args.description ?: "",
                        recurrenceRule = args.recurrenceRule ?: "",
                        timeZone = args.timeZone ?: TimeZone.getDefault().id.ifBlank { "UTC" },
                        calendarName = args.calendarName ?: "Personal",
                        attendeeEmails = args.attendees.orEmpty(),
                        reminderMinutes = args.reminders.orEmpty().ifEmpty { listOf(10) },
                        sourceApp = args.sourceApp ?: "manual",
                        sourceReference = args.sourceReference ?: "",
                    ),
                    operationId = operationId,
                    actor = "broadcast",
                )
                Log.d("CalendarReceiver", "CREATE_EVENT receipt=$receipt")
            } catch (e: Exception) {
                Log.e("CalendarReceiver", "Create event failed", e)
            }
        }
    }

    private fun handleCheckConflict(context: Context, argsJson: String) {
        launchAsync("CHECK_CONFLICT") {
            try {
                val args = gson.fromJson(argsJson, CheckConflictArgs::class.java)
                val db = CalendarDatabase.getDatabase(context)
                val now = CalendarDomainService(context.applicationContext, db)
                    .currentLogicalTime()
                    ?: throw IllegalStateException("Calendar scenario clock is unavailable")

                val conflicts = db.eventDao().getConflictingEvents(args.startTime, args.endTime)

                // Audit log
                db.auditEventDao().insert(
                    AuditEvent(
                        event_id = UUID.randomUUID().toString(),
                        event_type = "check_conflict",
                        details = gson.toJson(
                            mapOf(
                                "start_time" to args.startTime,
                                "end_time" to args.endTime,
                                "conflicts_found" to conflicts.size
                            )
                        ),
                        timestamp = now,
                    )
                )

                Log.d("CalendarReceiver", "Conflict check: ${conflicts.size} conflicts found")
            } catch (e: Exception) {
                Log.e("CalendarReceiver", "Check conflict failed", e)
            }
        }
    }

    private fun handleQueryState(context: Context) {
        launchAsync("QUERY_STATE") {
            try {
                val db = CalendarDatabase.getDatabase(context)
                val events = db.eventDao().getAll()
                val handles = db.scopedHandleDao().getAll()
                val audits = db.auditEventDao().getAll()
                val state = db.appRuntimeStateDao().getAll()

                Log.d("CalendarReceiver", "State: ${events.size} events, ${handles.size} handles")
            } catch (e: Exception) {
                Log.e("CalendarReceiver", "Query state failed", e)
            }
        }
    }

    companion object {
        private val receiverScope = CoroutineScope(
            SupervisorJob() + Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "calendar-command-receiver").apply { isDaemon = true }
            }.asCoroutineDispatcher()
        )
    }
}
