package com.dynamicworld.calendar.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material3.Divider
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dynamicworld.calendar.database.entities.Event
import com.dynamicworld.calendar.domain.CalendarEditorPolicy
import com.dynamicworld.calendar.domain.CalendarDisplayPolicy
import java.time.LocalDate

/**
 * Seven-day timeline reusing the day view's canvas conventions: hour grid,
 * minute-derived event placement, all-day strip and a current-time indicator
 * in today's column. Week boundaries follow the week-start preference.
 */
@Composable
fun WeekScheduleScreen(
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
    var weekOffset by remember { mutableIntStateOf(0) }
    val weekDays = remember(now, weekOffset, weekStartSunday, timeZoneId) {
        display.weekDays(now, weekOffset, weekStartSunday)
    }
    val todayKey = display.date(now)
    val eventsByDay = weekDays.associate { timestamp ->
        val day = display.date(timestamp)
        day to events.filter {
            display.rangeOnDay(it.start_time, it.end_time, day) != null
        }
    }

    Scaffold(
        modifier = Modifier.testTag("screen_calendar_week"),
        containerColor = Color(0xFFF7F8FB),
        floatingActionButton = {
            FloatingActionButton(onClick = onCreateEvent, containerColor = DayBlue, contentColor = Color.White) {
                Icon(Icons.Default.Add, contentDescription = "Create event")
            }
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
                    IconButton(onClick = onNavigateBack, modifier = Modifier.testTag("btn_week_view_back")) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                    Column(Modifier.weight(1f)) {
                        Text("Week", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                        Text(
                            "${display.format(weekDays.first(), "MMM d")} – ${display.format(weekDays.last(), "MMM d, yyyy")}",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (weekOffset != 0) {
                        Surface(
                            shape = RoundedCornerShape(20.dp),
                            color = Color(0xFFDCE8FF),
                            modifier = Modifier.clickable { weekOffset = 0 }.testTag("btn_week_today"),
                        ) {
                            Text(
                                "Today",
                                color = DayBlue,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                            )
                        }
                    }
                    IconButton(onClick = { weekOffset -= 1 }, modifier = Modifier.testTag("btn_previous_week")) {
                        Icon(Icons.Default.ChevronLeft, contentDescription = "Previous week")
                    }
                    IconButton(onClick = { weekOffset += 1 }, modifier = Modifier.testTag("btn_next_week")) {
                        Icon(Icons.Default.ChevronRight, contentDescription = "Next week")
                    }
                }
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            CalendarViewSwitcher(current = "week", onSelect = onSwitchView)
            WeekDayHeader(weekDays = weekDays, todayKey = todayKey, display = display)
            val allDayByDay = weekDays.map { day ->
                eventsByDay[display.date(day)].orEmpty().filter { it.is_all_day }
            }
            if (allDayByDay.any { it.isNotEmpty() }) {
                Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).padding(vertical = 4.dp)) {
                    androidx.compose.foundation.layout.Spacer(Modifier.width(44.dp))
                    weekDays.forEachIndexed { index, _ ->
                        Column(
                            Modifier.weight(1f).padding(horizontal = 1.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            allDayByDay[index].take(2).forEach { event ->
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = if (event.status == "cancelled") Color(0xFFE8E9ED) else calendarSourceColor(event.source_app, sourceColors).copy(alpha = 0.18f),
                                    modifier = Modifier.fillMaxWidth()
                                        .clickable { onOpenEvent(event) }
                                        .testTag("week_all_day_${event.event_id}"),
                                ) {
                                    Text(
                                        if (event.status == "cancelled") "Cancelled · ${event.title}" else event.title,
                                        style = MaterialTheme.typography.labelSmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
            WeekTimeline(
                display = display,
                weekDays = weekDays,
                eventsByDay = eventsByDay,
                sourceColors = sourceColors,
                now = now,
                todayKey = todayKey,
                modifier = Modifier.fillMaxSize(),
                onOpenEvent = onOpenEvent,
                onCreateEventAt = onCreateEventAt,
            )
        }
    }
}

@Composable
private fun WeekDayHeader(weekDays: List<Long>, todayKey: LocalDate, display: CalendarDisplayPolicy) {
    Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).padding(vertical = 6.dp)) {
        androidx.compose.foundation.layout.Spacer(Modifier.width(44.dp))
        weekDays.forEach { day ->
            val isToday = display.date(day) == todayKey
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    display.format(day, "EEE"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Box(
                    Modifier.size(26.dp).background(if (isToday) DayBlue else Color.Transparent, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        display.format(day, "d"),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = if (isToday) FontWeight.Bold else FontWeight.Normal,
                        color = if (isToday) Color.White else MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }
    }
}

@Composable
private fun WeekTimeline(
    display: CalendarDisplayPolicy,
    weekDays: List<Long>,
    eventsByDay: Map<LocalDate, List<Event>>,
    sourceColors: Map<String, Int>,
    now: Long,
    todayKey: LocalDate,
    modifier: Modifier = Modifier,
    onOpenEvent: (Event) -> Unit,
    onCreateEventAt: (Long) -> Unit,
) {
    val dayStart = FIRST_HOUR * 60
    val canvasHeight = ((LAST_HOUR - FIRST_HOUR) * HOUR_HEIGHT_DP).dp
    val scrollState = rememberScrollState()
    Row(modifier.verticalScroll(scrollState).height(canvasHeight)) {
        // Hour gutter
        Column(Modifier.width(44.dp).height(canvasHeight)) {
            (FIRST_HOUR until LAST_HOUR).forEach { hour ->
                Box(Modifier.fillMaxWidth().height(HOUR_HEIGHT_DP.dp)) {
                    Text(
                        timelineHourLabel(hour),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp, start = 4.dp),
                    )
                }
            }
        }
        weekDays.forEach { dayMillis ->
            val dayKey = display.date(dayMillis)
            val dayEvents = eventsByDay[dayKey].orEmpty()
                .filterNot { it.is_all_day }
                .sortedBy(Event::start_time)
            WeekDayColumn(
                display = display,
                dayMillis = dayMillis,
                events = dayEvents,
                isToday = dayKey == todayKey,
                sourceColors = sourceColors,
                now = now,
                dayStart = dayStart,
                canvasHeight = canvasHeight,
                modifier = Modifier.weight(1f),
                onOpenEvent = onOpenEvent,
                onCreateEventAt = onCreateEventAt,
            )
        }
    }
}

@Composable
private fun WeekDayColumn(
    display: CalendarDisplayPolicy,
    dayMillis: Long,
    events: List<Event>,
    isToday: Boolean,
    sourceColors: Map<String, Int>,
    now: Long,
    dayStart: Int,
    canvasHeight: androidx.compose.ui.unit.Dp,
    modifier: Modifier = Modifier,
    onOpenEvent: (Event) -> Unit,
    onCreateEventAt: (Long) -> Unit,
) {
    val layouts = remember(events) { layoutEvents(events) }
    BoxWithConstraints(
        modifier.height(canvasHeight)
            .background(if (isToday) Color(0x11315DAD) else Color.Transparent)
            .pointerInput(dayMillis, display.timeZoneId) {
                detectTapGestures { tapOffset ->
                    val pxPerMinute = HOUR_HEIGHT_DP.dp.toPx() / 60f
                    val minutes = dayStart + (tapOffset.y / pxPerMinute).toInt()
                    val snapped = (minutes / 30) * 30
                    if (snapped in dayStart until LAST_HOUR * 60) {
                        onCreateEventAt(display.atMinute(display.date(dayMillis), snapped))
                    }
                }
            },
    ) {
        val columnWidth = maxWidth
        Column(Modifier.fillMaxSize()) {
            (FIRST_HOUR until LAST_HOUR).forEach { _ ->
                Box(Modifier.fillMaxWidth().height(HOUR_HEIGHT_DP.dp)) {
                    Box(Modifier.fillMaxWidth().height(1.dp).background(HourLine))
                }
            }
        }
        layouts.forEach { layout ->
            val event = layout.event
            val range = display.rangeOnDay(event.start_time, event.end_time, display.date(dayMillis))
                ?: return@forEach
            if (range.last <= dayStart) return@forEach
            val start = range.first.coerceAtLeast(dayStart)
            val end = range.last.coerceAtMost(LAST_HOUR * 60)
            val top = ((start - dayStart) * HOUR_HEIGHT_DP / 60f).dp
            val height = (((end - start).coerceAtLeast(30) * HOUR_HEIGHT_DP / 60f).coerceAtLeast(30f)).dp
            val laneWidth = columnWidth / layout.laneCount
            Surface(
                shape = RoundedCornerShape(6.dp),
                color = when {
                    event.status == "cancelled" -> Color(0xFFE8E9ED)
                    event.temporal_state == "in_progress" -> Color(0xFFD8F2E8)
                    else -> calendarSourceColor(event.source_app, sourceColors).copy(alpha = 0.22f)
                },
                modifier = Modifier
                    .offset(x = laneWidth * layout.lane, y = top)
                    .width(laneWidth - 2.dp)
                    .height(height)
                    .clickable { onOpenEvent(event) }
                    .semantics {
                        contentDescription = calendarSourceColorDescription(event.source_app, sourceColors)
                    }
                    .testTag("week_event_${event.event_id}"),
            ) {
                Text(
                    if (event.status == "cancelled") "Cancelled · ${event.title}" else event.title,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                )
            }
        }
        val nowMinutes = display.minutes(now)
        if (isToday && nowMinutes in dayStart until LAST_HOUR * 60) {
            val y = ((nowMinutes - dayStart) * HOUR_HEIGHT_DP / 60f).dp
            Row(Modifier.offset(y = y).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(7.dp).background(Color(0xFFD93025), CircleShape))
                Divider(color = Color(0xFFD93025), modifier = Modifier.weight(1f))
            }
        }
    }
}
