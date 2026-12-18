package com.dynamicworld.calendar.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.dynamicworld.calendar.database.entities.Event
import com.dynamicworld.calendar.domain.CalendarEditorPolicy
import com.dynamicworld.calendar.domain.CalendarOperationReceipt
import com.dynamicworld.calendar.domain.RecurrenceExpander
import com.dynamicworld.calendar.domain.RecurringEditScope
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

@OptIn(ExperimentalMaterial3Api::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
fun CreateEventScreen(
    viewModel: CalendarViewModel,
    onNavigateBack: () -> Unit,
    existingEvent: Event? = null,
    initialRequestId: Long = 0L,
    initialTitle: String = "",
    initialStartTime: Long? = null,
    initialEndTime: Long? = null,
    initialLocation: String = "",
    initialDescription: String = "",
    initialSourceApp: String = "manual",
    initialSourceReference: String = "",
) {
    val scope = rememberCoroutineScope()
    val worldNow by viewModel.worldNow.collectAsState()
    val defaultTimeZoneId = remember { CalendarEditorPolicy.defaultTimeZoneId() }

    if (worldNow <= 0L) {
        Surface(modifier = Modifier.fillMaxSize()) {
            Text(
                text = "Loading calendar time…",
                modifier = Modifier.padding(24.dp),
            )
        }
        return
    }

    // Freeze the version and original values when the editor opens. If a world
    // event or user changes the event while this screen is open, the save must
    // conflict rather than silently overwriting newer state.
    val editBase = remember(existingEvent?.event_id) { existingEvent }
    // A clock update may refresh the surrounding app, but it must not replace
    // a time the user has already chosen in this editing request.
    val defaultStart = remember(editBase?.event_id, initialRequestId) {
        CalendarEditorPolicy.defaultStart(worldNow)
    }
    val draftStart = remember(editBase?.event_id, initialRequestId, initialStartTime, defaultStart) {
        editBase?.start_time ?: initialStartTime?.takeIf { it >= 0L } ?: defaultStart
    }
    val draftEnd = remember(editBase?.event_id, initialRequestId, initialEndTime, draftStart) {
        editBase?.let { if (it.is_all_day) CalendarEditorPolicy.allDayLastDate(it.end_time, it.time_zone) else it.end_time }
            ?: initialEndTime?.takeIf { it > draftStart } ?: (draftStart + 3_600_000L)
    }
    var title by remember(editBase?.event_id, initialRequestId, initialTitle) {
        mutableStateOf(editBase?.title ?: initialTitle)
    }
    var location by remember(editBase?.event_id, initialRequestId, initialLocation) {
        mutableStateOf(editBase?.location ?: initialLocation)
    }
    var description by remember(editBase?.event_id, initialRequestId, initialDescription) {
        mutableStateOf(editBase?.description ?: initialDescription)
    }
    var startTime by remember(editBase?.event_id, initialRequestId, draftStart) {
        mutableStateOf(draftStart)
    }
    var endTime by remember(editBase?.event_id, initialRequestId, draftEnd) {
        mutableStateOf(draftEnd)
    }
    var recurrenceRule by remember(editBase?.event_id, initialRequestId) {
        mutableStateOf(editBase?.recurrence_rule.orEmpty())
    }
    var timeZone by remember(editBase?.event_id, initialRequestId) {
        mutableStateOf(editBase?.time_zone?.ifBlank { defaultTimeZoneId } ?: defaultTimeZoneId)
    }
    var calendarName by remember(editBase?.event_id, initialRequestId) {
        mutableStateOf(editBase?.calendar_name?.ifBlank { "Personal" } ?: "Personal")
    }
    var attendeesInput by remember(editBase?.event_id, initialRequestId) {
        mutableStateOf(editBase?.attendees.orEmpty().replace(",", ", "))
    }
    var conferenceUrl by remember(editBase?.event_id, initialRequestId) { mutableStateOf(editBase?.conference_url.orEmpty()) }
    var rsvpStatus by remember(editBase?.event_id, initialRequestId) { mutableStateOf(editBase?.rsvp_status ?: "none") }
    val defaultReminderPref by viewModel.defaultReminderMinutes.collectAsState()
    var reminderMinutes by remember(editBase?.event_id, initialRequestId, defaultReminderPref) {
        mutableStateOf(
            editBase?.reminders?.let { parseReminderMinutes(it).toSet() }
                ?: if (defaultReminderPref < 0) emptySet() else setOf(defaultReminderPref),
        )
    }
    var isAllDay by remember(editBase?.event_id, initialRequestId) {
        mutableStateOf(editBase?.is_all_day ?: false)
    }
    var eventType by remember(editBase?.event_id, initialRequestId) {
        mutableStateOf(editBase?.event_type ?: "NORMAL")
    }
    var excludedDates by remember(editBase?.event_id, initialRequestId) {
        mutableStateOf(
            editBase?.excluded_dates
                ?.let { RecurrenceExpander.parseExcludedDates(it) }
                ?.sorted()
                ?: emptyList(),
        )
    }
    var showCustomRecurrence by remember { mutableStateOf(false) }
    var showScheduleEditor by remember { mutableStateOf(false) }
    var showDiscardDialog by remember { mutableStateOf(false) }
    var conflictingEvents by remember { mutableStateOf<List<Event>>(emptyList()) }
    var showConflictDialog by remember { mutableStateOf(false) }
    var showRecurringEditDialog by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }

    fun receiptMessage(receipt: CalendarOperationReceipt): String = when (receipt.error) {
        "conflict" -> "This event changed while you were editing. Go back, review the latest state, and try again."
        "invalid_time_range" -> "End time must be after start time."
        "missing_title" -> "Add an event title."
        "not_found" -> "This event no longer exists."
        "invalid_timezone" -> "Choose a supported event timezone."
        "missing_calendar" -> "Choose a calendar."
        "invalid_attendee" -> "Enter complete attendee email addresses."
        "invalid_reminder" -> "Choose a supported reminder time."
        else -> receipt.error.ifBlank { "The event could not be saved." }
    }

    /** All-day drafts keep the domain convention: endTime is the inclusive
     * last day at 00:00; CalendarDomainService converts it to the 24:00
     * boundary when persisting. */
    fun applyAllDay(enabled: Boolean) {
        isAllDay = enabled
        errorMessage = ""
        if (enabled) {
            CalendarEditorPolicy.replaceTime(startTime, 0, 0, timeZone)?.let { startTime = it }
            val normalizedEnd = CalendarEditorPolicy.replaceTime(endTime, 0, 0, timeZone) ?: startTime
            endTime = if (normalizedEnd >= startTime) normalizedEnd else startTime
        }
    }

    suspend fun persist(editScope: RecurringEditScope = RecurringEditScope.SERIES): Boolean {
        saving = true
        val receipt = if (editBase == null) {
            viewModel.createEvent(
                title = title.trim(),
                startTime = startTime,
                endTime = if (isAllDay) CalendarEditorPolicy.dayEnd(endTime, timeZone) else endTime,
                location = location.trim(),
                description = description.trim(),
                recurrenceRule = recurrenceRule,
                timeZone = timeZone,
                calendarName = calendarName,
                attendeeEmails = parseAttendeeEmails(attendeesInput),
                reminderMinutes = reminderMinutes.toList(),
                conferenceUrl = conferenceUrl,
                rsvpStatus = rsvpStatus,
                isAllDay = isAllDay,
                eventType = eventType,
                excludedDates = excludedDates,
                sourceApp = initialSourceApp,
                sourceReference = initialSourceReference,
            )
        } else {
            viewModel.updateEvent(
                event = editBase,
                title = title.trim(),
                startTime = startTime,
                endTime = if (isAllDay) CalendarEditorPolicy.dayEnd(endTime, timeZone) else endTime,
                location = location.trim(),
                description = description.trim(),
                recurrenceRule = recurrenceRule,
                timeZone = timeZone,
                calendarName = calendarName,
                attendeeEmails = parseAttendeeEmails(attendeesInput),
                reminderMinutes = reminderMinutes.toList(),
                conferenceUrl = conferenceUrl,
                rsvpStatus = rsvpStatus,
                isAllDay = isAllDay,
                eventType = eventType,
                excludedDates = excludedDates,
                editScope = editScope,
            )
        }
        saving = false
        return if (receipt.status == "succeeded") {
            errorMessage = ""
            true
        } else {
            errorMessage = receiptMessage(receipt)
            false
        }
    }

    // Compare the editable values, not a sticky "touched" flag: undoing a
    // change returns to a clean draft. Provider updates keep editBase frozen.
    val draftValues = listOf(
        title, location, description, startTime, endTime, recurrenceRule, timeZone,
        calendarName, attendeesInput, conferenceUrl, rsvpStatus, reminderMinutes,
        isAllDay, eventType, excludedDates,
    )
    val originalValues = listOf(
        editBase?.title ?: initialTitle,
        editBase?.location ?: initialLocation,
        editBase?.description ?: initialDescription,
        draftStart, draftEnd, editBase?.recurrence_rule.orEmpty(),
        editBase?.time_zone?.ifBlank { defaultTimeZoneId } ?: defaultTimeZoneId,
        editBase?.calendar_name?.ifBlank { "Personal" } ?: "Personal",
        editBase?.attendees.orEmpty().replace(",", ", "),
        editBase?.conference_url.orEmpty(), editBase?.rsvp_status ?: "none",
        editBase?.reminders?.let { parseReminderMinutes(it).toSet() }
            ?: if (defaultReminderPref < 0) emptySet() else setOf(defaultReminderPref),
        editBase?.is_all_day ?: false, editBase?.event_type ?: "NORMAL",
        editBase?.excluded_dates?.let { RecurrenceExpander.parseExcludedDates(it) }?.sorted()
            ?: emptyList<Long>(),
    )
    // Top-bar callbacks must read the latest comparison after recomposition.
    val hasUnsavedChanges by rememberUpdatedState(draftValues != originalValues)

    fun requestNavigateBack() {
        if (saving) return
        if (hasUnsavedChanges) showDiscardDialog = true else onNavigateBack()
    }

    suspend fun saveOrChooseRecurringScope() {
        if (editBase != null && editBase.recurrence_rule.isNotBlank() && editBase.series_role == "master") {
            showRecurringEditDialog = true
        } else if (persist()) {
            onNavigateBack()
        }
    }

    fun requestSave() {
        if (saving) return
        errorMessage = when {
            title.isBlank() -> "Add an event title."
            (!isAllDay && endTime <= startTime) || (isAllDay && endTime < startTime) ->
                "End time must be after start time."
            parseAttendeeEmails(attendeesInput).any { !isValidEmail(it) } ->
                "Enter complete attendee email addresses."
            else -> ""
        }
        if (errorMessage.isNotBlank()) return
        // Reserve the action before launching to ignore double taps while
        // conflict checking / persistence is in flight.
        saving = true
        scope.launch {
            try {
                val conflicts = viewModel.checkConflict(startTime, endTime)
                    .filter { it.event_id != editBase?.event_id }
                if (conflicts.isNotEmpty()) {
                    conflictingEvents = conflicts
                    showConflictDialog = true
                } else {
                    saveOrChooseRecurringScope()
                }
            } finally {
                saving = false
            }
        }
    }

    BackHandler { requestNavigateBack() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (editBase == null) "New event" else "Edit event") },
                navigationIcon = {
                    IconButton(
                        onClick = ::requestNavigateBack,
                        enabled = !saving,
                        modifier = Modifier.testTag("btn_back_event_editor"),
                    ) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    TextButton(
                        onClick = ::requestSave,
                        enabled = !saving,
                        modifier = Modifier.testTag(if (editBase == null) "btn_save_event" else "btn_update_event"),
                    ) { Text(if (saving) "Saving…" else "Save") }
                },
            )
        },
        bottomBar = {
            if (errorMessage.isNotBlank()) {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth().testTag("event_editor_error"),
                ) {
                    Text(
                        errorMessage,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }
        },
    ) { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding).padding(16.dp)
                .verticalScroll(rememberScrollState())
                .testTag("screen_event_editor"),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            OutlinedTextField(
                value = title,
                onValueChange = { title = it; errorMessage = "" },
                label = { Text("Title") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("input_event_title"),
            )

            if (editBase == null && initialSourceApp != "manual") {
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth().testTag("event_source_context"),
                ) {
                    Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                        Text(
                            text = when (initialSourceApp) {
                                "sms", "messages" -> "From Messages"
                                "ticketbooking" -> "From Travel"
                                else -> "From another app"
                            },
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                        if (initialSourceReference.isNotBlank()) {
                            Text(
                                "Linked to the source item so later changes can update this event.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.testTag("event_source_reference"),
                            )
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("All day", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Text(
                        if (isAllDay) "Shown without a start or end time" else "Starts and ends at a set time",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = isAllDay,
                    onCheckedChange = { applyAllDay(it) },
                    modifier = Modifier.testTag("toggle_all_day"),
                )
            }

            Card(
                modifier = Modifier.fillMaxWidth().clickable { showScheduleEditor = true }
                    .testTag("btn_edit_event_schedule"),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Icon(Icons.Default.Schedule, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Date and time", style = MaterialTheme.typography.labelLarge)
                        Text(
                            if (isAllDay) CalendarEditorPolicy.dateHeader(startTime, timeZone)
                            else CalendarEditorPolicy.dateTime(startTime, timeZone),
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.testTag("event_start_summary"),
                        )
                        Text(
                            if (isAllDay) {
                                "All day · ends ${CalendarEditorPolicy.dateHeader(endTime, timeZone)}"
                            } else {
                                "Ends ${CalendarEditorPolicy.dateTime(endTime, timeZone)}"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.testTag("event_end_summary"),
                        )
                        Text(
                            timeZoneLabel(timeZone),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.testTag("event_timezone_summary"),
                        )
                    }
                    Text("Change", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
                }
            }

            val sources by viewModel.sources.collectAsState()
            val calendarOptions = remember(sources, calendarName) {
                val fromSources = sources.map { it.display_name to it.display_name }
                val current = calendarName.takeIf { name -> name.isNotBlank() && fromSources.none { it.first == name } }
                    ?.let { listOf(it to it) }
                    ?: emptyList()
                (fromSources + current).ifEmpty { CALENDAR_OPTIONS }
            }
            EditorChoiceSection(
                title = "Calendar",
                options = calendarOptions,
                selected = calendarName,
                tagPrefix = "calendar_choice",
                optionColors = sources.associate { it.display_name to it.color_argb },
                onSelect = { calendarName = it },
            )

            val recurrenceSelected = if (recurrenceRule.isBlank() ||
                RECURRENCE_OPTIONS.any { it.first == recurrenceRule }
            ) {
                recurrenceRule
            } else {
                CUSTOM_RECURRENCE
            }
            EditorChoiceSection(
                title = "Repeats",
                options = RECURRENCE_OPTIONS + (CUSTOM_RECURRENCE to "Custom…"),
                selected = recurrenceSelected,
                tagPrefix = "recurrence_choice",
                onSelect = { selected ->
                    if (selected == CUSTOM_RECURRENCE) showCustomRecurrence = true
                    else recurrenceRule = selected
                },
            )
            if (recurrenceRule.isNotBlank()) {
                Text(
                    RecurrenceExpander.describe(recurrenceRule, timeZone),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("recurrence_summary"),
                )
            }
            if (excludedDates.isNotEmpty()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().testTag("excluded_dates_row"),
                ) {
                    Text(
                        "Skipped occurrences: ${excludedDates.size}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        onClick = { excludedDates = emptyList() },
                        modifier = Modifier.testTag("btn_clear_excluded_dates"),
                    ) { Text("Restore all") }
                }
            }

            EditorChoiceSection(
                title = "Importance",
                options = IMPORTANCE_OPTIONS,
                selected = eventType,
                tagPrefix = "event_type_choice",
                onSelect = { eventType = it },
            )

            EditorChoiceSection(
                title = "Timezone",
                options = remember(defaultTimeZoneId) {
                    (TIME_ZONE_OPTIONS + (defaultTimeZoneId to timeZoneLabel(defaultTimeZoneId)))
                        .distinctBy { it.first }
                },
                selected = timeZone,
                tagPrefix = "timezone_choice",
                onSelect = { timeZone = it },
            )

            OutlinedTextField(
                value = attendeesInput,
                onValueChange = { attendeesInput = it; errorMessage = "" },
                label = { Text("Guests") },
                supportingText = { Text("Email addresses separated by commas") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                modifier = Modifier.fillMaxWidth().testTag("input_event_attendees"),
            )

            ReminderSection(
                selected = reminderMinutes,
                onChange = { reminderMinutes = it },
            )

            OutlinedTextField(
                value = conferenceUrl,
                onValueChange = { conferenceUrl = it },
                label = { Text("Video meeting link (optional)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("input_event_conference_url"),
            )
            if (attendeesInput.isNotBlank()) {
                EditorChoiceSection(
                    title = "Your response",
                    options = RSVP_OPTIONS,
                    selected = rsvpStatus,
                    tagPrefix = "rsvp_choice",
                    onSelect = { rsvpStatus = it },
                )
            }

            OutlinedTextField(
                value = location,
                onValueChange = { location = it },
                label = { Text("Location (optional)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("input_event_location"),
            )
            OutlinedTextField(
                value = description,
                onValueChange = { description = it },
                label = { Text("Notes (optional)") },
                minLines = 3,
                maxLines = 5,
                modifier = Modifier.fillMaxWidth().testTag("input_event_description"),
            )

        }
    }

    if (showScheduleEditor) {
        ScheduleEditorDialog(
            initialStart = startTime,
            initialEnd = endTime,
            timeZoneId = timeZone,
            isAllDay = isAllDay,
            onDismiss = { showScheduleEditor = false },
            onConfirm = { newStart, newEnd ->
                startTime = newStart
                endTime = newEnd
                errorMessage = ""
                showScheduleEditor = false
            },
        )
    }

    if (showCustomRecurrence) {
        CustomRecurrenceDialog(
            initialRule = recurrenceRule,
            timeZoneId = timeZone,
            defaultUntilMillis = CalendarEditorPolicy.datePickerSelection(
                CalendarEditorPolicy.plusLocalDays(startTime, 30, timeZone),
                timeZone,
            ),
            onDismiss = { showCustomRecurrence = false },
            onConfirm = { rule ->
                recurrenceRule = rule
                showCustomRecurrence = false
            },
        )
    }

    if (showConflictDialog) {
        ConflictDialog(
            conflictingEvents = conflictingEvents,
            onDismiss = { showConflictDialog = false },
            onForceSave = {
                showConflictDialog = false
                scope.launch { saveOrChooseRecurringScope() }
            },
        )
    }

    if (showDiscardDialog) {
        AlertDialog(
            onDismissRequest = { showDiscardDialog = false },
            title = { Text("Discard changes?") },
            text = { Text("Your changes haven't been saved.") },
            confirmButton = {
                TextButton(
                    onClick = { showDiscardDialog = false; onNavigateBack() },
                    modifier = Modifier.testTag("btn_discard_event_changes"),
                ) { Text("Discard") }
            },
            dismissButton = {
                TextButton(
                    onClick = { showDiscardDialog = false },
                    modifier = Modifier.testTag("btn_keep_editing_event"),
                ) { Text("Keep editing") }
            },
            modifier = Modifier.semantics { testTagsAsResourceId = true }
                .testTag("discard_event_changes_dialog"),
        )
    }

    if (showRecurringEditDialog) {
        RecurringEditScopeDialog(
            onDismiss = { showRecurringEditDialog = false },
            onSelect = { selected ->
                showRecurringEditDialog = false
                scope.launch {
                    if (persist(selected)) onNavigateBack()
                }
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
private fun RecurringEditScopeDialog(
    onDismiss: () -> Unit,
    onSelect: (RecurringEditScope) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Edit repeating event") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("This event repeats. Choose which events to change.")
                Text("The choice is recorded with the calendar change and synced to the system calendar.", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            Column(horizontalAlignment = Alignment.End) {
                TextButton(onClick = { onSelect(RecurringEditScope.SERIES) }, modifier = Modifier.testTag("btn_edit_entire_series")) {
                    Text("Entire series")
                }
                TextButton(onClick = { onSelect(RecurringEditScope.INSTANCE) }, modifier = Modifier.testTag("btn_edit_this_instance")) {
                    Text("This event only")
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag("btn_edit_series_cancel")) { Text("Cancel") }
        },
        modifier = Modifier.semantics { testTagsAsResourceId = true }.testTag("recurring_edit_scope_dialog"),
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EditorChoiceSection(
    title: String,
    options: List<Pair<String, String>>,
    selected: String,
    tagPrefix: String,
    onSelect: (String) -> Unit,
    optionColors: Map<String, Int> = emptyMap(),
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
        options.chunked(2).forEach { rowOptions ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                rowOptions.forEach { (value, label) ->
                    FilterChip(
                        selected = selected == value,
                        onClick = { onSelect(value) },
                        label = {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                optionColors[value]?.let { argb ->
                                    Box(Modifier.size(8.dp).background(Color(argb), CircleShape))
                                }
                                Text(label)
                            }
                        },
                        modifier = Modifier.weight(1f).testTag("${tagPrefix}_${choiceTag(value)}"),
                    )
                }
                if (rowOptions.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReminderSection(
    selected: Set<Int>,
    onChange: (Set<Int>) -> Unit,
) {
    val options = listOf(-1 to "None", 10 to "10 min", 30 to "30 min", 60 to "1 hour", 1440 to "1 day")
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Notifications", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
        options.chunked(2).forEach { rowOptions ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                rowOptions.forEach { (minutes, label) ->
                    FilterChip(
                        selected = if (minutes < 0) selected.isEmpty() else minutes in selected,
                        onClick = {
                            onChange(
                                if (minutes < 0) emptySet()
                                else if (minutes in selected) selected - minutes
                                else selected + minutes,
                            )
                        },
                        label = { Text(label) },
                        modifier = Modifier.weight(1f).testTag(
                            if (minutes < 0) "reminder_none" else "reminder_${minutes}_minutes",
                        ),
                    )
                }
            }
        }
    }
}

private fun parseAttendeeEmails(value: String): List<String> = value
    .split(',', ';', '\n')
    .map { it.trim().lowercase() }
    .filter { it.isNotBlank() }
    .distinct()

private fun parseReminderMinutes(value: String): List<Int> = value
    .split(',')
    .mapNotNull { it.trim().toIntOrNull() }
    .filter { it in 0..10_080 }
    .distinct()

private fun isValidEmail(value: String): Boolean =
    Regex("^[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)+$").matches(value)

private fun timeZoneLabel(value: String): String = when (value) {
    "UTC" -> "UTC"
    "Asia/Shanghai" -> "Shanghai · UTC+08:00"
    "America/Los_Angeles" -> "Los Angeles · Pacific Time"
    "Europe/London" -> "London · UK Time"
    else -> value
}

private fun choiceTag(value: String): String = value
    .ifBlank { "none" }
    .lowercase()
    .replace(Regex("[^a-z0-9]+"), "_")
    .trim('_')

private val CALENDAR_OPTIONS = listOf(
    "Personal" to "Personal",
    "Work" to "Work",
    "Family" to "Family",
)

private const val CUSTOM_RECURRENCE = "custom"

private val RECURRENCE_OPTIONS = listOf(
    "" to "Doesn't repeat",
    "FREQ=DAILY" to "Daily",
    "FREQ=WEEKLY" to "Weekly",
    "FREQ=WEEKLY;BYDAY=MO,TU,WE,TH,FR" to "Weekdays",
    "FREQ=MONTHLY" to "Monthly",
)

private val IMPORTANCE_OPTIONS = listOf(
    "NORMAL" to "Normal",
    "IMPORTANT" to "Important",
)

private val TIME_ZONE_OPTIONS = listOf(
    "UTC" to "UTC",
    "Asia/Shanghai" to "Shanghai",
    "America/Los_Angeles" to "Los Angeles",
    "Europe/London" to "London",
)

private enum class ScheduleBoundary { START, END }

@OptIn(ExperimentalMaterial3Api::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
private fun ScheduleEditorDialog(
    initialStart: Long,
    initialEnd: Long,
    timeZoneId: String,
    isAllDay: Boolean = false,
    onDismiss: () -> Unit,
    onConfirm: (Long, Long) -> Unit,
) {
    var draftStart by remember(initialStart, timeZoneId) { mutableStateOf(initialStart) }
    var draftEnd by remember(initialEnd, timeZoneId) { mutableStateOf(initialEnd) }
    var preserveDuration by remember { mutableStateOf(true) }
    var preservedDurationMs by remember(initialStart, initialEnd) {
        mutableStateOf((initialEnd - initialStart).coerceAtLeast(1L))
    }
    var datePickerBoundary by remember { mutableStateOf<ScheduleBoundary?>(null) }
    var timePickerBoundary by remember { mutableStateOf<ScheduleBoundary?>(null) }
    var error by remember { mutableStateOf("") }

    fun setStart(value: Long) {
        draftStart = value
        if (preserveDuration) {
            draftEnd = value + preservedDurationMs
        }
        error = ""
    }

    fun setEnd(value: Long) {
        draftEnd = value
        preserveDuration = false
        if (value > draftStart) preservedDurationMs = value - draftStart
        error = ""
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Date and time") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                ScheduleBoundaryRow(
                    label = "Starts",
                    timestamp = draftStart,
                    timeZoneId = timeZoneId,
                    boundaryTag = "start",
                    showTime = !isAllDay,
                    onPickDate = { datePickerBoundary = ScheduleBoundary.START },
                    onPickTime = { timePickerBoundary = ScheduleBoundary.START },
                )

                if (!isAllDay) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        FilterChip(
                            selected = preserveDuration,
                            onClick = {
                                if (!preserveDuration) {
                                    if (draftEnd > draftStart) preservedDurationMs = draftEnd - draftStart
                                }
                                preserveDuration = !preserveDuration
                            },
                            label = {
                                val minutes = ((draftEnd - draftStart) / 60_000L).coerceAtLeast(1L)
                                Text("Keep ${durationLabel(minutes)}")
                            },
                            modifier = Modifier.testTag("toggle_keep_event_duration"),
                        )
                        Text(
                            CalendarEditorPolicy.timeRange(draftStart, draftEnd, timeZoneId),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.testTag("schedule_range_summary"),
                        )
                    }
                } else {
                    Text(
                        "All day · ${CalendarEditorPolicy.dateHeader(draftStart, timeZoneId)} – " +
                            CalendarEditorPolicy.dateHeader(draftEnd, timeZoneId),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("schedule_range_summary"),
                    )
                }

                ScheduleBoundaryRow(
                    label = "Ends",
                    timestamp = draftEnd,
                    timeZoneId = timeZoneId,
                    boundaryTag = "end",
                    showTime = !isAllDay,
                    onPickDate = { datePickerBoundary = ScheduleBoundary.END },
                    onPickTime = { timePickerBoundary = ScheduleBoundary.END },
                )

                if (!isAllDay) {
                    Text("Duration", style = MaterialTheme.typography.labelLarge)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(30, 60, 90).forEach { minutes ->
                            val durationMs = minutes * 60_000L
                            FilterChip(
                                selected = draftEnd - draftStart == durationMs,
                                onClick = {
                                    val (_, nextEnd) = CalendarEditorPolicy.withDuration(draftStart, minutes)
                                    preservedDurationMs = nextEnd - draftStart
                                    draftEnd = nextEnd
                                    preserveDuration = true
                                    error = ""
                                },
                                label = {
                                    Text(
                                        when (minutes) {
                                            30 -> "30 min"
                                            60 -> "1 hr"
                                            else -> "1 hr 30 min"
                                        },
                                    )
                                },
                                modifier = Modifier.testTag("duration_${minutes}_minutes"),
                            )
                        }
                    }
                }
                if (error.isNotBlank()) {
                    Text(
                        error,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.testTag("schedule_editor_error"),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if ((!isAllDay && draftEnd <= draftStart) || (isAllDay && draftEnd < draftStart)) {
                        error = "End time must be after start time."
                    } else {
                        onConfirm(draftStart, draftEnd)
                    }
                },
                modifier = Modifier.testTag("btn_schedule_done"),
            ) { Text("Done") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag("btn_schedule_cancel")) {
                Text("Cancel")
            }
        },
        modifier = Modifier.semantics { testTagsAsResourceId = true }.testTag("schedule_editor_dialog"),
    )

    datePickerBoundary?.let { boundary ->
        val current = if (boundary == ScheduleBoundary.START) draftStart else draftEnd
        key("date-$boundary-$current-$timeZoneId") {
            val pickerState = rememberDatePickerState(
                initialSelectedDateMillis = CalendarEditorPolicy.datePickerSelection(current, timeZoneId),
            )
            DatePickerDialog(
                onDismissRequest = { datePickerBoundary = null },
                confirmButton = {
                    TextButton(
                        onClick = {
                            pickerState.selectedDateMillis?.let { selection ->
                                val replacement = CalendarEditorPolicy.replaceDate(
                                    current,
                                    selection,
                                    timeZoneId,
                                )
                                if (boundary == ScheduleBoundary.START) setStart(replacement)
                                else setEnd(replacement)
                            }
                            datePickerBoundary = null
                        },
                        modifier = Modifier.testTag("btn_confirm_event_${boundary.name.lowercase()}_date"),
                    ) { Text("Done") }
                },
                dismissButton = {
                    TextButton(onClick = { datePickerBoundary = null }) { Text("Cancel") }
                },
                modifier = Modifier.semantics { testTagsAsResourceId = true }
                    .testTag("dialog_event_${boundary.name.lowercase()}_date"),
            ) {
                DatePicker(
                    state = pickerState,
                    modifier = Modifier.testTag("picker_event_${boundary.name.lowercase()}_date"),
                )
            }
        }
    }

    timePickerBoundary?.let { boundary ->
        val current = if (boundary == ScheduleBoundary.START) draftStart else draftEnd
        val clock = CalendarEditorPolicy.timeInput(current, timeZoneId).split(':')
        key("time-$boundary-$current-$timeZoneId") {
            var hourText by remember { mutableStateOf(clock[0]) }
            var minuteText by remember { mutableStateOf(clock[1]) }
            val hour = hourText.toIntOrNull()
            val minute = minuteText.toIntOrNull()
            val validTime = hour != null && hour in 0..23 && minute != null && minute in 0..59
            AlertDialog(
                onDismissRequest = { timePickerBoundary = null },
                title = { Text(if (boundary == ScheduleBoundary.START) "Start time" else "End time") },
                text = {
                    // Ordinary fields avoid the pinned clock's overlapping
                    // dial hit regions and TimeInput's minute-key focus bug.
                    Column(
                        modifier = Modifier.testTag("picker_event_${boundary.name.lowercase()}_time"),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text("24-hour time · $timeZoneId", style = MaterialTheme.typography.bodyMedium)
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            OutlinedTextField(
                                value = hourText,
                                onValueChange = { if (it.length <= 2 && it.all { c -> c in '0'..'9' }) hourText = it },
                                label = { Text("Hour") },
                                supportingText = { Text("00–23") },
                                isError = hourText.isNotEmpty() && (hour == null || hour !in 0..23),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                                    .testTag("input_event_${boundary.name.lowercase()}_hour"),
                            )
                            OutlinedTextField(
                                value = minuteText,
                                onValueChange = { if (it.length <= 2 && it.all { c -> c in '0'..'9' }) minuteText = it },
                                label = { Text("Minute") },
                                supportingText = { Text("00–59") },
                                isError = minuteText.isNotEmpty() && (minute == null || minute !in 0..59),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                                    .testTag("input_event_${boundary.name.lowercase()}_minute"),
                            )
                        }
                    }
                },
                confirmButton = {
                    TextButton(
                        enabled = validTime,
                        onClick = {
                            if (!validTime) return@TextButton
                            CalendarEditorPolicy.replaceTime(
                                current,
                                requireNotNull(hour),
                                requireNotNull(minute),
                                timeZoneId,
                            )?.let { replacement ->
                                if (boundary == ScheduleBoundary.START) setStart(replacement)
                                else setEnd(replacement)
                            }
                            timePickerBoundary = null
                        },
                        modifier = Modifier.testTag("btn_confirm_event_${boundary.name.lowercase()}_time"),
                    ) { Text("Done") }
                },
                dismissButton = {
                    TextButton(onClick = { timePickerBoundary = null }) { Text("Cancel") }
                },
                modifier = Modifier.semantics { testTagsAsResourceId = true }
                    .testTag("dialog_event_${boundary.name.lowercase()}_time"),
            )
        }
    }
}

private fun durationLabel(minutes: Long): String = when {
    minutes < 60L -> "$minutes min"
    minutes % 60L == 0L -> "${minutes / 60L} hr"
    else -> "${minutes / 60L} hr ${minutes % 60L} min"
}

@Composable
private fun ScheduleBoundaryRow(
    label: String,
    timestamp: Long,
    timeZoneId: String,
    boundaryTag: String,
    showTime: Boolean = true,
    onPickDate: () -> Unit,
    onPickTime: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, fontWeight = FontWeight.SemiBold)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = onPickDate,
                modifier = Modifier.weight(1.5f).testTag("btn_event_${boundaryTag}_date"),
            ) {
                Text(CalendarEditorPolicy.dateHeader(timestamp, timeZoneId))
            }
            if (showTime) {
                OutlinedButton(
                    onClick = onPickTime,
                    modifier = Modifier.weight(0.8f).testTag("btn_event_${boundaryTag}_time"),
                ) {
                    Text(CalendarEditorPolicy.timeInput(timestamp, timeZoneId))
                }
            }
        }
    }
}

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
private fun ConflictDialog(
    conflictingEvents: List<Event>,
    onDismiss: () -> Unit,
    onForceSave: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Time conflict") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("This overlaps with:")
                conflictingEvents.forEach { event ->
                    Text("• ${event.title} · ${CalendarEditorPolicy.dateTime(event.start_time, event.time_zone)}")
                }
                Text("Save it anyway?", fontWeight = FontWeight.Bold)
            }
        },
        confirmButton = {
            TextButton(onClick = onForceSave, modifier = Modifier.testTag("btn_conflict_force_create")) {
                Text("Save anyway")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag("btn_conflict_cancel")) {
                Text("Review")
            }
        },
        modifier = Modifier.semantics { testTagsAsResourceId = true }.testTag("conflict_dialog"),
    )
}

private val RSVP_OPTIONS = listOf(
    "none" to "No response",
    "accepted" to "Going",
    "tentative" to "Maybe",
    "declined" to "Not going",
)

private val CUSTOM_FREQ_OPTIONS = listOf(
    "DAILY" to "Daily",
    "WEEKLY" to "Weekly",
    "MONTHLY" to "Monthly",
    "YEARLY" to "Yearly",
)

private val CUSTOM_WEEKDAY_OPTIONS = listOf(
    "MO" to "Mon", "TU" to "Tue", "WE" to "Wed", "TH" to "Thu",
    "FR" to "Fri", "SA" to "Sat", "SU" to "Sun",
)

private enum class RecurrenceEnd { NEVER, COUNT, UNTIL }

/**
 * Editor for the custom RRULE subset the app can store (FREQ/INTERVAL/COUNT/
 * UNTIL/BYDAY). The produced rule round-trips through RecurrenceExpander.
 */
@OptIn(ExperimentalMaterial3Api::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
private fun CustomRecurrenceDialog(
    initialRule: String,
    timeZoneId: String,
    defaultUntilMillis: Long,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    val initialParts = remember(initialRule) {
        initialRule.removePrefix("RRULE:").split(';')
            .mapNotNull {
                val key = it.substringBefore('=', "").trim().uppercase()
                val value = it.substringAfter('=', "").trim()
                if (key.isBlank() || value.isBlank()) null else key to value
            }
            .toMap()
    }
    var freq by remember { mutableStateOf(initialParts["FREQ"]?.takeIf { f -> CUSTOM_FREQ_OPTIONS.any { it.first == f } } ?: "WEEKLY") }
    var intervalText by remember { mutableStateOf(initialParts["INTERVAL"] ?: "1") }
    var selectedDays by remember {
        mutableStateOf(initialParts["BYDAY"].orEmpty().split(',').map { it.trim() }.filter { it.isNotBlank() }.toSet())
    }
    var endMode by remember {
        mutableStateOf(
            when {
                initialParts["COUNT"] != null -> RecurrenceEnd.COUNT
                initialParts["UNTIL"] != null -> RecurrenceEnd.UNTIL
                else -> RecurrenceEnd.NEVER
            },
        )
    }
    var countText by remember { mutableStateOf(initialParts["COUNT"] ?: "10") }
    var untilMillis by remember { mutableStateOf(defaultUntilMillis) }
    var showUntilPicker by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Custom recurrence") },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.verticalScroll(rememberScrollState()),
            ) {
                EditorChoiceSection(
                    title = "Frequency",
                    options = CUSTOM_FREQ_OPTIONS,
                    selected = freq,
                    tagPrefix = "custom_freq",
                    onSelect = { freq = it },
                )
                OutlinedTextField(
                    value = intervalText,
                    onValueChange = { intervalText = it.filter(Char::isDigit).take(3) },
                    label = { Text("Repeat every (interval)") },
                    supportingText = {
                        Text(
                            when (freq) {
                                "DAILY" -> "1 = every day, 2 = every other day"
                                "WEEKLY" -> "1 = every week, 2 = every other week"
                                "MONTHLY" -> "1 = every month"
                                else -> "1 = every year"
                            },
                        )
                    },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth().testTag("input_recurrence_interval"),
                )
                if (freq == "WEEKLY") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("On days", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                        CUSTOM_WEEKDAY_OPTIONS.chunked(4).forEach { rowOptions ->
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                rowOptions.forEach { (code, label) ->
                                    FilterChip(
                                        selected = code in selectedDays,
                                        onClick = {
                                            selectedDays = if (code in selectedDays) selectedDays - code else selectedDays + code
                                        },
                                        label = { Text(label, style = MaterialTheme.typography.labelSmall) },
                                        modifier = Modifier.weight(1f).testTag("custom_byday_$code"),
                                    )
                                }
                                if (rowOptions.size < 4) {
                                    repeat(4 - rowOptions.size) { Spacer(Modifier.weight(1f)) }
                                }
                            }
                        }
                    }
                }
                EditorChoiceSection(
                    title = "Ends",
                    options = listOf(
                        RecurrenceEnd.NEVER.name to "Never",
                        RecurrenceEnd.COUNT.name to "After N times",
                        RecurrenceEnd.UNTIL.name to "On a date",
                    ),
                    selected = endMode.name,
                    tagPrefix = "custom_end",
                    onSelect = { endMode = RecurrenceEnd.valueOf(it) },
                )
                when (endMode) {
                    RecurrenceEnd.COUNT -> OutlinedTextField(
                        value = countText,
                        onValueChange = { countText = it.filter(Char::isDigit).take(4) },
                        label = { Text("Number of occurrences") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth().testTag("input_recurrence_count"),
                    )
                    RecurrenceEnd.UNTIL -> OutlinedButton(
                        onClick = { showUntilPicker = true },
                        modifier = Modifier.fillMaxWidth().testTag("btn_recurrence_until"),
                    ) {
                        Text(
                            SimpleDateFormat("EEE, MMM dd, yyyy", Locale.US).apply {
                                timeZone = TimeZone.getTimeZone("UTC")
                            }.format(Date(untilMillis)),
                        )
                    }
                    RecurrenceEnd.NEVER -> Unit
                }
                if (error.isNotBlank()) {
                    Text(error, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("custom_recurrence_error"))
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val interval = intervalText.toIntOrNull()?.coerceAtLeast(1) ?: 0
                    if (interval < 1) {
                        error = "Interval must be at least 1."
                        return@TextButton
                    }
                    val rule = StringBuilder("FREQ=$freq")
                    if (interval > 1) rule.append(";INTERVAL=$interval")
                    if (freq == "WEEKLY" && selectedDays.isNotEmpty()) {
                        val ordered = CUSTOM_WEEKDAY_OPTIONS.map { it.first }.filter { it in selectedDays }
                        rule.append(";BYDAY=${ordered.joinToString(",")}")
                    }
                    when (endMode) {
                        RecurrenceEnd.COUNT -> {
                            val count = countText.toIntOrNull()?.coerceAtLeast(1) ?: 0
                            if (count < 1) {
                                error = "Occurrences must be at least 1."
                                return@TextButton
                            }
                            rule.append(";COUNT=$count")
                        }
                        RecurrenceEnd.UNTIL -> {
                            val until = SimpleDateFormat("yyyyMMdd'T'235959'Z'", Locale.US).apply {
                                timeZone = TimeZone.getTimeZone("UTC")
                            }.format(Date(untilMillis))
                            rule.append(";UNTIL=$until")
                        }
                        RecurrenceEnd.NEVER -> Unit
                    }
                    onConfirm(rule.toString())
                },
                modifier = Modifier.testTag("btn_custom_recurrence_done"),
            ) { Text("Done") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag("btn_custom_recurrence_cancel")) { Text("Cancel") }
        },
        modifier = Modifier.semantics { testTagsAsResourceId = true }.testTag("custom_recurrence_dialog"),
    )

    if (showUntilPicker) {
        val pickerState = rememberDatePickerState(initialSelectedDateMillis = untilMillis)
        DatePickerDialog(
            onDismissRequest = { showUntilPicker = false },
            confirmButton = {
                TextButton(
                    onClick = {
                        pickerState.selectedDateMillis?.let { untilMillis = it }
                        showUntilPicker = false
                    },
                    modifier = Modifier.testTag("btn_confirm_recurrence_until"),
                ) { Text("Done") }
            },
            dismissButton = {
                TextButton(onClick = { showUntilPicker = false }) { Text("Cancel") }
            },
            modifier = Modifier.semantics { testTagsAsResourceId = true }.testTag("dialog_recurrence_until"),
        ) {
            DatePicker(state = pickerState, modifier = Modifier.testTag("picker_recurrence_until"))
        }
    }
}
