package com.dynamicworld.calendar.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.dynamicworld.calendar.database.entities.Event
import com.dynamicworld.calendar.domain.CalendarEditorPolicy
import com.dynamicworld.calendar.domain.RecurrenceExpander
import com.dynamicworld.calendar.system.CalendarEventMerge
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
fun EventDetailScreen(
    event: Event,
    sourceColors: Map<String, Int> = emptyMap(),
    sourceNames: Map<String, String> = emptyMap(),
    viewModel: CalendarViewModel,
    onNavigateBack: () -> Unit,
    onEdit: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var showCancelDialog by remember { mutableStateOf(false) }
    var showRsvpMenu by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf("") }
    val externallyManaged = CalendarEventMerge.isExternal(event)

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Event details") },
                navigationIcon = {
                    IconButton(
                        onClick = onNavigateBack,
                        modifier = Modifier.testTag("btn_back_event_detail"),
                    ) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding).padding(16.dp)
                .verticalScroll(rememberScrollState())
                .testTag("event_detail_${event.event_id}"),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            ) {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(event.title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = stateColor(event.temporal_state).copy(alpha = 0.13f),
                        ) {
                            Text(
                                event.temporal_state.replace('_', ' ').replaceFirstChar { it.uppercase() },
                                color = stateColor(event.temporal_state),
                                style = MaterialTheme.typography.labelLarge,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            )
                        }
                        if (event.event_type == "IMPORTANT") {
                            Surface(
                                shape = RoundedCornerShape(50),
                                color = MaterialTheme.colorScheme.errorContainer,
                                modifier = Modifier.testTag("event_detail_important_${event.event_id}"),
                            ) {
                                Text(
                                    "Important",
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                    style = MaterialTheme.typography.labelLarge,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                )
                            }
                        }
                    }
                    if (event.is_all_day) {
                        DetailLine(
                            "All day",
                            if (CalendarEditorPolicy.dayKey(event.start_time, event.time_zone) ==
                                CalendarEditorPolicy.dayKey(event.end_time - 1L, event.time_zone)
                            ) {
                                CalendarEditorPolicy.dateHeader(event.start_time, event.time_zone)
                            } else {
                                "${CalendarEditorPolicy.dateHeader(event.start_time, event.time_zone)} – " +
                                    CalendarEditorPolicy.dateHeader(event.end_time - 1L, event.time_zone)
                            },
                        )
                    }
                    DetailLine("Starts", CalendarEditorPolicy.dateTime(event.start_time, event.time_zone))
                    DetailLine("Ends", CalendarEditorPolicy.dateTime(event.end_time, event.time_zone))
                    if (event.location.isNotBlank()) {
                        val latitude = event.location_latitude
                        val longitude = event.location_longitude
                        if (latitude != null && longitude != null) {
                            Column(
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                                modifier = Modifier.fillMaxWidth()
                                    .clickable {
                                        val label = Uri.encode(event.location.ifBlank { event.title })
                                        val geo = Uri.parse("geo:$latitude,$longitude?q=$latitude,$longitude($label)")
                                        runCatching {
                                            context.startActivity(Intent(Intent.ACTION_VIEW, geo))
                                        }
                                    }
                                    .testTag("event_detail_location_map_${event.event_id}"),
                            ) {
                                Text("Location", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                                    Text(
                                        event.location,
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Text("Open in Maps", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
                                }
                            }
                        } else {
                            DetailLine("Location", event.location)
                        }
                    }
                    if (event.description.isNotBlank()) DetailLine("Notes", event.description)
                    DetailLine(
                        "Calendar",
                        calendarSourceDisplayName(event.source_app, event.calendar_name, sourceNames),
                    )
                    Row(
                        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                        modifier = Modifier.testTag("event_detail_source_${event.event_id}"),
                    ) {
                        androidx.compose.foundation.layout.Box(
                            Modifier.size(8.dp)
                                .background(calendarSourceColor(event.source_app, sourceColors), androidx.compose.foundation.shape.CircleShape)
                                .semantics {
                                    contentDescription = calendarSourceColorDescription(event.source_app, sourceColors)
                                },
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            "Source · ${calendarSourceDisplayName(event.source_app, event.calendar_name, sourceNames)}",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    DetailLine("Timezone", event.time_zone)
                    if (event.recurrence_rule.isNotBlank()) {
                        DetailLine("Repeats", RecurrenceExpander.describe(event.recurrence_rule, event.time_zone))
                        val skipped = event.excluded_dates.split(',').mapNotNull { it.trim().toLongOrNull() }
                        if (skipped.isNotEmpty()) {
                            DetailLine(
                                "Skipped occurrences",
                                skipped.sorted().joinToString("\n") {
                                    CalendarEditorPolicy.dateHeader(it, event.time_zone)
                                },
                            )
                        }
                    }
                    if (event.series_role == "exception") {
                        DetailLine("Repeating event", "This event only")
                        event.original_instance_start?.let {
                            DetailLine("Original occurrence", CalendarEditorPolicy.dateTime(it, event.time_zone))
                        }
                    } else if (event.series_role == "master") {
                        DetailLine("Repeating event", "Entire series")
                    }
                    event.attendees.takeIf { it.isNotBlank() }?.let {
                        DetailLine("Guests", it.split(',').joinToString("\n") { email -> email.trim() })
                    }
                    if (event.conference_url.isNotBlank()) DetailLine("Video meeting", event.conference_url)
                    if (event.rsvp_status != "none") DetailLine("Your response", rsvpLabel(event.rsvp_status))
                    if (event.attendees.isNotBlank() && !externallyManaged) {
                        OutlinedButton(
                            onClick = { showRsvpMenu = true },
                            modifier = Modifier.fillMaxWidth().testTag("btn_change_rsvp_${event.event_id}"),
                        ) { Text(if (event.rsvp_status == "none") "Respond to invitation" else "Change response") }
                    }
                    DetailLine("Notifications", reminderLabel(event.reminders))
                    if (externallyManaged) {
                        DetailLine(
                            "Management",
                            "Read-only event from Android Calendar",
                        )
                    }
                    if (event.sync_state != "synced") {
                        DetailLine("Sync", event.sync_state.replace('_', ' ').replaceFirstChar { it.uppercase() })
                    }
                    if (event.status_reason.isNotBlank()) {
                        Text(event.status_reason, color = MaterialTheme.colorScheme.error)
                    }
                }
            }

            if (errorMessage.isNotBlank()) {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth().testTag("event_detail_error"),
                ) {
                    Text(
                        errorMessage,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }

            if (event.status != "cancelled" && !externallyManaged) {
                Button(
                    onClick = onEdit,
                    modifier = Modifier.fillMaxWidth().testTag("btn_edit_event_${event.event_id}"),
                ) {
                    Icon(Icons.Default.Edit, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text("Edit event")
                }
                OutlinedButton(
                    onClick = { showCancelDialog = true },
                    modifier = Modifier.fillMaxWidth().testTag("btn_cancel_event_${event.event_id}"),
                ) {
                    Icon(Icons.Default.Delete, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(if (event.source_app == "manual") "Remove event" else "Cancel calendar entry")
                }
            }
        }
    }

    if (showCancelDialog) {
        val isRecurring = event.recurrence_rule.isNotBlank()
        AlertDialog(
            onDismissRequest = { showCancelDialog = false },
            title = {
                Text(
                    when {
                        isRecurring -> "Delete repeating event?"
                        event.source_app == "manual" -> "Remove event?"
                        else -> "Cancel calendar entry?"
                    },
                )
            },
            text = {
                Text(
                    when {
                        isRecurring -> "“${event.title}” repeats. Delete just this occurrence or the entire series."
                        event.source_app == "manual" -> "This removes “${event.title}” from the active schedule."
                        else -> "The cancelled entry remains visible under All for lifecycle history."
                    },
                )
            },
            confirmButton = {
                if (isRecurring) {
                    Column(horizontalAlignment = androidx.compose.ui.Alignment.End) {
                        TextButton(
                            onClick = {
                                scope.launch {
                                    val receipt = viewModel.deleteEventOccurrence(event)
                                    if (receipt.status == "succeeded") {
                                        showCancelDialog = false
                                        onNavigateBack()
                                    } else {
                                        errorMessage = receipt.error.ifBlank { "The event could not be changed." }
                                        showCancelDialog = false
                                    }
                                }
                            },
                            modifier = Modifier.testTag("btn_delete_this_occurrence"),
                        ) { Text("This event only") }
                        TextButton(
                            onClick = {
                                scope.launch {
                                    val receipt = viewModel.deleteEvent(event)
                                    if (receipt.status == "succeeded") {
                                        showCancelDialog = false
                                        onNavigateBack()
                                    } else {
                                        errorMessage = receipt.error.ifBlank { "The event could not be changed." }
                                        showCancelDialog = false
                                    }
                                }
                            },
                            modifier = Modifier.testTag("btn_confirm_cancel_event"),
                        ) { Text("Entire series") }
                    }
                } else {
                    TextButton(
                        onClick = {
                            scope.launch {
                                val receipt = viewModel.deleteEvent(event)
                                if (receipt.status == "succeeded") {
                                    showCancelDialog = false
                                    onNavigateBack()
                                } else {
                                    errorMessage = receipt.error.ifBlank { "The event could not be changed." }
                                    showCancelDialog = false
                                }
                            }
                        },
                        modifier = Modifier.testTag("btn_confirm_cancel_event"),
                    ) { Text("Confirm") }
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showCancelDialog = false },
                    modifier = Modifier.testTag("btn_keep_event"),
                ) { Text("Keep event") }
            },
            modifier = Modifier.semantics { testTagsAsResourceId = true }
                .testTag("cancel_event_dialog"),
        )
    }

    if (showRsvpMenu) {
        AlertDialog(
            onDismissRequest = { showRsvpMenu = false },
            title = { Text("Your response") },
            text = { Text("Let the organizer know whether you plan to attend.") },
            confirmButton = {
                Column(horizontalAlignment = androidx.compose.ui.Alignment.End) {
                    listOf("accepted" to "Going", "tentative" to "Maybe", "declined" to "Not going").forEach { (status, label) ->
                        TextButton(onClick = {
                            scope.launch {
                                val receipt = viewModel.respondToEvent(event, status)
                                if (receipt.status == "succeeded") showRsvpMenu = false
                                else errorMessage = receipt.error.ifBlank { "Response could not be saved." }
                            }
                        }, modifier = Modifier.testTag("btn_rsvp_${status}_${event.event_id}")) { Text(label) }
                    }
                }
            },
            dismissButton = { TextButton(onClick = { showRsvpMenu = false }) { Text("Cancel") } },
            modifier = Modifier.semantics { testTagsAsResourceId = true }.testTag("rsvp_dialog_${event.event_id}"),
        )
    }
}

@Composable
private fun DetailLine(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyLarge)
    }
}

private fun sourceLabel(source: String): String = when (source) {
    "manual", "gui" -> "This calendar"
    "ticketbooking" -> "Ticket Booking"
    "sms" -> "Messages"
    "email" -> "Email"
    else -> source.ifBlank { "This calendar" }.replaceFirstChar { it.uppercase() }
}

private fun reminderLabel(value: String): String {
    val minutes = value.split(',').mapNotNull { it.trim().toIntOrNull() }.distinct().sorted()
    if (minutes.isEmpty()) return "None"
    return minutes.joinToString(" · ") { minute ->
        when {
            minute < 60 -> "$minute min before"
            minute % 60 == 0 -> "${minute / 60} hr before"
            else -> "$minute min before"
        }
    }
}

private fun rsvpLabel(value: String): String = when (value) {
    "accepted" -> "Going"
    "tentative" -> "Maybe"
    "declined" -> "Not going"
    else -> "No response"
}
