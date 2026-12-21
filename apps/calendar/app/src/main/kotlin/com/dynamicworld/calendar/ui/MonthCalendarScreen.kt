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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dynamicworld.calendar.database.entities.Event
import com.dynamicworld.calendar.domain.CalendarEditorPolicy
import com.dynamicworld.calendar.domain.CalendarDisplayPolicy
import java.time.DayOfWeek
import java.time.YearMonth

private val MonthBlue = Color(0xFF315DAD)
private val MonthCanvas = Color(0xFFF7F8FB)
@Composable
fun MonthCalendarScreen(
    events: List<Event>,
    sourceColors: Map<String, Int> = emptyMap(),
    now: Long,
    weekStartSunday: Boolean = false,
    onNavigateBack: () -> Unit,
    onOpenEvent: (Event) -> Unit,
    onCreateEvent: () -> Unit,
    onCreateEventAt: (Long) -> Unit = {},
    onSwitchView: (String) -> Unit = {},
) {
    val timeZoneId = CalendarEditorPolicy.defaultTimeZoneId()
    val display = remember(timeZoneId) { CalendarDisplayPolicy(timeZoneId) }
    val initial = display.date(now)
    var monthOffset by remember { mutableIntStateOf(0) }
    var selectedDay by remember { mutableIntStateOf(initial.dayOfMonth) }
    val visibleMonth = YearMonth.from(initial).plusMonths(monthOffset.toLong())
    val daysInMonth = visibleMonth.lengthOfMonth()
    val firstDayOfWeek = if (weekStartSunday) DayOfWeek.SUNDAY else DayOfWeek.MONDAY
    val leadingCells = (visibleMonth.atDay(1).dayOfWeek.value - firstDayOfWeek.value + 7) % 7
    val eventsByDay = (1..daysInMonth).associateWith { day ->
        events.filter {
            display.rangeOnDay(it.start_time, it.end_time, visibleMonth.atDay(day)) != null
        }
    }
    val selectedEvents = eventsByDay[selectedDay].orEmpty().sortedBy(Event::start_time)
    val selectedDate = visibleMonth.atDay(selectedDay.coerceAtMost(daysInMonth))
    val selectedDaySlot = display.atMinute(selectedDate, 9 * 60)

    Scaffold(
        modifier = Modifier.testTag("screen_calendar_month"),
        containerColor = MonthCanvas,
        floatingActionButton = {
            FloatingActionButton(
                onClick = { onCreateEventAt(selectedDaySlot) },
                containerColor = MonthBlue,
                contentColor = Color.White,
                modifier = Modifier.testTag("btn_month_create_event"),
            ) { Icon(Icons.Default.Add, contentDescription = "Create event") }
        },
        topBar = {
            Surface(
                color = MaterialTheme.colorScheme.surface,
                shadowElevation = 1.dp,
                modifier = Modifier.statusBarsPadding(),
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = onNavigateBack, modifier = Modifier.testTag("btn_month_back")) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                    Text(
                        display.format(display.atMinute(visibleMonth.atDay(1)), "MMMM yyyy"),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(
                        onClick = {
                            monthOffset -= 1
                            selectedDay = 1
                        },
                        modifier = Modifier.testTag("btn_previous_month"),
                    ) { Icon(Icons.Default.ChevronLeft, contentDescription = "Previous month") }
                    IconButton(
                        onClick = {
                            monthOffset += 1
                            selectedDay = 1
                        },
                        modifier = Modifier.testTag("btn_next_month"),
                    ) { Icon(Icons.Default.ChevronRight, contentDescription = "Next month") }
                }
            }
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(bottom = 96.dp),
        ) {
            item {
                CalendarViewSwitcher(current = "month", onSelect = onSwitchView)
            }
            item {
                Surface(color = MaterialTheme.colorScheme.surface) {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 14.dp)) {
                        Row(Modifier.fillMaxWidth()) {
                            val weekLabels = if (weekStartSunday) {
                                listOf("Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat")
                            } else {
                                listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
                            }
                            weekLabels.forEach { label ->
                                Text(
                                    label,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        val totalCells = leadingCells + daysInMonth
                        val rows = (totalCells + 6) / 7
                        repeat(rows) { row ->
                            Row(Modifier.fillMaxWidth()) {
                                repeat(7) { column ->
                                    val cell = row * 7 + column
                                    val day = cell - leadingCells + 1
                                    if (day !in 1..daysInMonth) {
                                        Spacer(Modifier.weight(1f).height(68.dp))
                                    } else {
                                        val dayEvents = eventsByDay[day].orEmpty()
                                        val isToday = monthOffset == 0 && day == initial.dayOfMonth
                                        MonthDayCell(
                                            day = day,
                                            eventColors = dayEvents.map {
                                                calendarSourceColor(it.source_app, sourceColors)
                                            },
                                            selected = day == selectedDay,
                                            today = isToday,
                                            onClick = { selectedDay = day },
                                            modifier = Modifier.weight(1f),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            item {
                Row(
                    Modifier.fillMaxWidth().padding(start = 20.dp, top = 20.dp, end = 20.dp, bottom = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Bottom,
                ) {
                    Column {
                        Text(
                            display.format(display.atMinute(selectedDate), "EEEE, MMMM d"),
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            if (selectedEvents.isEmpty()) "No events" else "${selectedEvents.size} event${if (selectedEvents.size == 1) "" else "s"}",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (monthOffset != 0) {
                        Surface(
                            shape = RoundedCornerShape(20.dp),
                            color = Color(0xFFDCE8FF),
                            modifier = Modifier.clickable {
                                monthOffset = 0
                                selectedDay = initial.dayOfMonth
                            }.testTag("btn_month_today"),
                        ) {
                            Text("Today", color = MonthBlue, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp))
                        }
                    }
                }
            }
            if (selectedEvents.isEmpty()) {
                item {
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = MaterialTheme.colorScheme.surface,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    ) {
                        Text(
                            "A clear day. Tap + to schedule something.",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(18.dp),
                        )
                    }
                }
            } else {
                items(selectedEvents, key = { it.event_id }) { event ->
                    MonthAgendaRow(event = event, sourceColors = sourceColors, display = display, onClick = { onOpenEvent(event) })
                }
            }
        }
    }
}

@Composable
private fun MonthDayCell(
    day: Int,
    eventColors: List<Color>,
    selected: Boolean,
    today: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.height(68.dp).clip(RoundedCornerShape(12.dp))
            .background(if (selected) Color(0xFFDCE8FF) else Color.Transparent)
            .clickable(onClick = onClick).testTag("month_day_$day")
            .padding(horizontal = 5.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier.size(28.dp).clip(CircleShape)
                .background(if (today) MonthBlue else Color.Transparent),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                day.toString(),
                color = if (today) Color.White else MaterialTheme.colorScheme.onSurface,
                fontWeight = if (selected || today) FontWeight.Bold else FontWeight.Normal,
            )
        }
        Spacer(Modifier.height(5.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            eventColors.take(3).forEach { eventColor ->
                Box(Modifier.size(5.dp).background(eventColor, CircleShape))
            }
        }
    }
}

@Composable
private fun MonthAgendaRow(event: Event, sourceColors: Map<String, Int>, display: CalendarDisplayPolicy, onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 5.dp)
            .clickable(onClick = onClick).testTag("month_event_${event.event_id}"),
    ) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.width(4.dp).height(44.dp).background(
                    if (event.status == "cancelled") Color.Gray else calendarSourceColor(event.source_app, sourceColors),
                    RoundedCornerShape(4.dp),
                ).semantics {
                    contentDescription = calendarSourceColorDescription(event.source_app, sourceColors)
                }
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(if (event.status == "cancelled") "Cancelled · ${event.title}" else event.title, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    if (event.is_all_day) {
                        "All day"
                    } else {
                        "${display.clock(event.start_time)}–${display.clock(event.end_time)}"
                    } + event.location.takeIf(String::isNotBlank)?.let { " · $it" }.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
