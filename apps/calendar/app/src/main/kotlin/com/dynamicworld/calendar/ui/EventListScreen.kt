package com.dynamicworld.calendar.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CalendarViewDay
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Divider
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dynamicworld.calendar.database.entities.Event
import com.dynamicworld.calendar.domain.CalendarEditorPolicy
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

private enum class EventFilter { UPCOMING, ALL, CANCELLED }

private val CalendarBlue = Color(0xFF315DAD)
private val CalendarCanvas = Color(0xFFF7F8FB)
private val CalendarDivider = Color(0xFFE7EAF0)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EventListScreen(
    events: List<Event>,
    sourceColors: Map<String, Int> = emptyMap(),
    sourceNames: Map<String, String> = emptyMap(),
    viewModel: CalendarViewModel,
    onNavigateToCreate: () -> Unit,
    onOpenEvent: (Event) -> Unit,
    onNavigateToDay: () -> Unit,
    onNavigateToMonth: () -> Unit,
    onNavigateToSearch: () -> Unit,
    onNavigateToSettings: () -> Unit,
    onSwitchView: (String) -> Unit = {},
) {
    val now by viewModel.worldNow.collectAsState()
    LaunchedEffect(now) {
        if (now > 0L) viewModel.reconcileTime(now)
    }
    var filter by remember { mutableStateOf(EventFilter.UPCOMING) }
    val upcomingCount = events.count {
        it.status != "cancelled" && it.temporal_state != "completed"
    }
    val filtered = events.filter { event ->
        val matchesFilter = when (filter) {
            EventFilter.UPCOMING -> event.status != "cancelled" && event.temporal_state != "completed"
            EventFilter.ALL -> true
            EventFilter.CANCELLED -> event.status == "cancelled"
        }
        matchesFilter
    }
    val sections = filtered.groupBy { CalendarEditorPolicy.dayKey(it.start_time) }

    Scaffold(
        containerColor = CalendarCanvas,
        floatingActionButton = {
            FloatingActionButton(
                onClick = onNavigateToCreate,
                containerColor = CalendarBlue,
                contentColor = Color.White,
                modifier = Modifier.testTag("btn_create_event"),
            ) { Icon(Icons.Default.Add, contentDescription = "Create event") }
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(bottom = 100.dp),
        ) {
            item {
                CalendarHeader(
                    now = now,
                    eventCount = events.size,
                    upcomingCount = upcomingCount,
                    onNavigateToDay = onNavigateToDay,
                    onNavigateToMonth = onNavigateToMonth,
                    onNavigateToSearch = onNavigateToSearch,
                    onNavigateToSettings = onNavigateToSettings,
                )
            }
            item {
                CalendarViewSwitcher(current = "schedule", onSelect = onSwitchView)
            }
            item {
                Row(
                    modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface)
                        .padding(start = 20.dp, top = 4.dp, end = 20.dp, bottom = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "Show",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    EventFilter.values().forEach { option ->
                        FilterChip(
                            selected = filter == option,
                            onClick = { filter = option },
                            label = { Text(option.name.lowercase().replaceFirstChar { it.uppercase() }) },
                            modifier = Modifier.testTag("filter_calendar_${option.name.lowercase()}"),
                        )
                    }
                }
            }
            if (sections.isEmpty()) {
                item { CalendarEmptyState(filter = filter, now = now) }
            } else {
                sections.forEach { (dayKey, dayEvents) ->
                    item(key = "header_$dayKey") {
                        DayHeader(timestamp = dayEvents.first().start_time, now = now, dayKey = dayKey)
                    }
                    items(dayEvents, key = { it.event_id }) { event ->
                        AgendaRow(
                            event = event,
                            now = now,
                            sourceColors = sourceColors,
                            sourceNames = sourceNames,
                            onOpen = { onOpenEvent(event) },
                        )
                        Divider(
                            color = CalendarDivider,
                            modifier = Modifier.padding(start = 100.dp, end = 20.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CalendarHeader(
    now: Long,
    eventCount: Int,
    upcomingCount: Int,
    onNavigateToDay: () -> Unit,
    onNavigateToMonth: () -> Unit,
    onNavigateToSearch: () -> Unit,
    onNavigateToSettings: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface)
            .padding(start = 20.dp, top = 18.dp, end = 20.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                "Schedule",
                style = MaterialTheme.typography.headlineLarge,
                fontWeight = FontWeight.Bold,
                letterSpacing = (-0.5).sp,
            )
            Text(
                when (eventCount) {
                    0 -> "No events scheduled"
                    1 -> "1 event · $upcomingCount upcoming"
                    else -> "$eventCount events · $upcomingCount upcoming"
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("calendar_sync_status"),
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = Color(0xFFEFF1F5),
                modifier = Modifier.clickable(onClick = onNavigateToSearch).testTag("btn_calendar_search"),
            ) {
                Icon(Icons.Default.Search, contentDescription = "Search calendar", tint = CalendarBlue, modifier = Modifier.padding(11.dp).size(19.dp))
            }
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = Color(0xFFEFF1F5),
                modifier = Modifier.clickable(onClick = onNavigateToSettings).testTag("btn_calendar_settings"),
            ) {
                Icon(Icons.Default.Settings, contentDescription = "Calendar settings", tint = CalendarBlue, modifier = Modifier.padding(11.dp).size(19.dp))
            }
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = Color(0xFFEFF1F5),
                modifier = Modifier.clickable(onClick = onNavigateToMonth).testTag("btn_calendar_month_view"),
            ) {
                Icon(
                    Icons.Default.CalendarMonth,
                    contentDescription = "Month view",
                    tint = CalendarBlue,
                    modifier = Modifier.padding(11.dp).size(19.dp),
                )
            }
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = Color(0xFFDCE8FF),
                modifier = Modifier.clickable(onClick = onNavigateToDay).testTag("btn_calendar_day_view"),
            ) {
                Row(Modifier.padding(horizontal = 11.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.CalendarViewDay, contentDescription = null, tint = CalendarBlue, modifier = Modifier.size(19.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("${dayOfMonth(now)}", color = CalendarBlue, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
private fun DayHeader(timestamp: Long, now: Long, dayKey: String) {
    val label = when (CalendarEditorPolicy.dayKey(timestamp)) {
        CalendarEditorPolicy.dayKey(now) -> "Today"
        CalendarEditorPolicy.dayKey(now + 86_400_000L) -> "Tomorrow"
        else -> CalendarEditorPolicy.dateSection(timestamp)
    }
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 20.dp, top = 18.dp, end = 20.dp, bottom = 8.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.testTag("calendar_day_$dayKey"),
        )
        Spacer(Modifier.width(8.dp))
        if (label in setOf("Today", "Tomorrow")) {
            Text(
                CalendarEditorPolicy.dateHeader(timestamp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun AgendaRow(
    event: Event,
    now: Long,
    sourceColors: Map<String, Int>,
    sourceNames: Map<String, String>,
    onOpen: () -> Unit,
) {
    val cancelled = event.status == "cancelled"
    val inProgress = event.temporal_state == "in_progress"
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onOpen)
            .background(MaterialTheme.colorScheme.surface)
            .padding(horizontal = 20.dp, vertical = 13.dp)
            .testTag("event_${event.event_id}"),
        verticalAlignment = Alignment.Top,
    ) {
        Column(modifier = Modifier.width(66.dp), horizontalAlignment = Alignment.End) {
            if (event.is_all_day) {
                Text(
                    "All day",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = if (cancelled) MaterialTheme.colorScheme.onSurfaceVariant else CalendarBlue,
                )
            } else {
                Text(
                    CalendarEditorPolicy.timeInput(event.start_time),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = if (cancelled) MaterialTheme.colorScheme.onSurfaceVariant else CalendarBlue,
                )
                Text(
                    CalendarEditorPolicy.timeInput(event.end_time),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(Modifier.width(14.dp))
        Surface(
            modifier = Modifier.width(4.dp).height(if (event.location.isBlank()) 54.dp else 74.dp),
            shape = RoundedCornerShape(3.dp),
            color = when {
                cancelled -> Color(0xFFB8BEC8)
                inProgress -> Color(0xFF1B7F64)
                else -> calendarSourceColor(event.source_app, sourceColors)
            },
        ) {}
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    event.title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = if (inProgress) FontWeight.Bold else FontWeight.SemiBold,
                    textDecoration = if (cancelled) TextDecoration.LineThrough else TextDecoration.None,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).testTag("event_title_${event.event_id}"),
                )
                if (inProgress || cancelled || event.status == "tentative" || event.sync_state != "synced") {
                    Spacer(Modifier.width(8.dp))
                    EventStateChip(event)
                }
            }
            if (event.location.isNotBlank()) {
                Spacer(Modifier.height(5.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        Icons.Default.LocationOn,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        event.location,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (event.status_reason.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    event.status_reason,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (event.status == "tentative") Color(0xFF8A5D00) else MaterialTheme.colorScheme.error,
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.testTag("event_source_${event.event_id}"),
            ) {
                Box(
                    Modifier.size(7.dp)
                        .background(calendarSourceColor(event.source_app, sourceColors), CircleShape)
                        .semantics {
                            contentDescription = calendarSourceColorDescription(event.source_app, sourceColors)
                        },
                )
                Spacer(Modifier.width(5.dp))
                Text(
                    calendarSourceDisplayName(event.source_app, event.calendar_name, sourceNames),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            eventContextLabel(event)?.let { contextLabel ->
                Spacer(Modifier.height(5.dp))
                Text(
                    contextLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("event_context_${event.event_id}"),
                )
            }
        }
    }
}

@Composable
private fun EventStateChip(event: Event) {
    val (label, background, foreground) = when {
        event.status == "cancelled" -> Triple("Cancelled", Color(0xFFFFE0E0), Color(0xFF9A2424))
        event.temporal_state == "in_progress" -> Triple("Now", Color(0xFFD8F2E8), Color(0xFF11654F))
        event.status == "tentative" -> Triple("Tentative", Color(0xFFFFEBC2), Color(0xFF755400))
        event.sync_state == "failed" -> Triple("Not synced", Color(0xFFFFE7BA), Color(0xFF795000))
        else -> Triple(event.sync_state.replaceFirstChar { it.uppercase() }, Color(0xFFE8EBF1), Color(0xFF4D5665))
    }
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = background,
        modifier = Modifier.testTag("event_status_${event.event_id}"),
    ) {
        Text(
            label,
            color = foreground,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
        )
    }
}

private fun eventContextLabel(event: Event): String? = when {
    event.sync_state == "pending" -> "Syncing…"
    event.sync_state == "failed" -> "Changes saved on this device"
    event.recurrence_rule.isNotBlank() -> "Repeating event"
    event.source_app.equals("sms", ignoreCase = true) ||
        event.source_app.equals("messages", ignoreCase = true) -> "Added from Messages"
    event.source_app.equals("email", ignoreCase = true) -> "Added from email"
    event.source_app.equals("ticket", ignoreCase = true) ||
        event.source_app.equals("ticketbooking", ignoreCase = true) -> "Added from travel"
    else -> null
}

@Composable
private fun CalendarEmptyState(filter: EventFilter, now: Long) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 42.dp, vertical = 80.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Surface(shape = CircleShape, color = Color(0xFFDCE8FF), modifier = Modifier.size(72.dp)) {
            Box(contentAlignment = Alignment.Center) {
                Text("${dayOfMonth(now)}", color = CalendarBlue, fontWeight = FontWeight.Bold, fontSize = 22.sp)
            }
        }
        Spacer(Modifier.height(20.dp))
        Text(
            "No ${filter.name.lowercase()} events",
            style = MaterialTheme.typography.titleLarge,
        )
        Spacer(Modifier.height(7.dp))
        Text(
            "Your schedule is clear. Use Search to look across every calendar.",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun dayOfMonth(timestamp: Long): String = SimpleDateFormat("d", Locale.US).apply {
    timeZone = TimeZone.getTimeZone(CalendarEditorPolicy.defaultTimeZoneId())
}.format(Date(timestamp.coerceAtLeast(1L)))

internal fun stateColor(state: String): Color = when (state) {
    "in_progress" -> Color(0xFF1B7F64)
    "completed" -> Color(0xFF657080)
    "cancelled" -> Color(0xFFB3261E)
    else -> CalendarBlue
}
