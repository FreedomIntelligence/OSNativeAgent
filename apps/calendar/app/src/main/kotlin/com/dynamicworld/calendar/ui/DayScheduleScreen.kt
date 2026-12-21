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
import androidx.compose.ui.unit.dp
import com.dynamicworld.calendar.database.entities.Event
import com.dynamicworld.calendar.domain.CalendarEditorPolicy
import com.dynamicworld.calendar.domain.CalendarDisplayPolicy

internal val DayBlue = Color(0xFF315DAD)
internal val HourLine = Color(0xFFE2E6ED)

internal const val FIRST_HOUR = 6
internal const val LAST_HOUR = 24
internal const val HOUR_HEIGHT_DP = 72

@Composable
fun DayScheduleScreen(
    events: List<Event>,
    sourceColors: Map<String, Int> = emptyMap(),
    now: Long,
    onNavigateBack: () -> Unit,
    onOpenEvent: (Event) -> Unit,
    onCreateEvent: () -> Unit,
    onCreateEventAt: (Long) -> Unit = {},
    onSwitchView: (String) -> Unit = {},
) {
    val timeZoneId = CalendarEditorPolicy.defaultTimeZoneId()
    val display = remember(timeZoneId) { CalendarDisplayPolicy(timeZoneId) }
    var dayOffset by remember { mutableIntStateOf(0) }
    val displayDate = display.date(now).plusDays(dayOffset.toLong())
    val displayDay = display.atMinute(displayDate)
    val dayEvents = events.filter {
        display.rangeOnDay(it.start_time, it.end_time, displayDate) != null
    }
        .sortedBy(Event::start_time)
    val allDayEvents = dayEvents.filter { it.is_all_day }
    val timedEvents = dayEvents.filterNot { it.is_all_day }
    val dayStartMillis = displayDay
    val isToday = dayOffset == 0
    Scaffold(
        modifier = Modifier.testTag("screen_calendar_day"),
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
                    IconButton(onClick = onNavigateBack, modifier = Modifier.testTag("btn_day_view_back")) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                    Column(Modifier.weight(1f)) {
                        Text(
                            if (isToday) "Today" else display.format(displayDay, "EEEE"),
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(display.format(displayDay, if (isToday) "EEEE, MMMM d" else "MMMM d, yyyy"), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (!isToday) {
                        Surface(
                            shape = RoundedCornerShape(20.dp),
                            color = Color(0xFFDCE8FF),
                            modifier = Modifier.clickable { dayOffset = 0 }.testTag("btn_day_today"),
                        ) {
                            Text(
                                "Today",
                                color = DayBlue,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                            )
                        }
                    }
                    IconButton(onClick = { dayOffset -= 1 }, modifier = Modifier.testTag("btn_previous_day")) {
                        Icon(Icons.Default.ChevronLeft, contentDescription = "Previous day")
                    }
                    IconButton(onClick = { dayOffset += 1 }, modifier = Modifier.testTag("btn_next_day")) {
                        Icon(Icons.Default.ChevronRight, contentDescription = "Next day")
                    }
                    Surface(shape = CircleShape, color = Color(0xFFDCE8FF)) {
                        Text(display.format(displayDay, "d"), color = DayBlue, fontWeight = FontWeight.Bold, modifier = Modifier.padding(12.dp))
                    }
                }
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            CalendarViewSwitcher(current = "day", onSelect = onSwitchView)
            if (allDayEvents.isNotEmpty()) {
                AllDayStrip(
                    events = allDayEvents,
                    sourceColors = sourceColors,
                    onOpenEvent = onOpenEvent,
                )
            }
            DayTimeline(
                display = display,
                events = timedEvents,
                sourceColors = sourceColors,
                now = now,
                showNowLine = isToday,
                dayStartMillis = dayStartMillis,
                modifier = Modifier.fillMaxSize(),
                onOpenEvent = onOpenEvent,
                onTapSlot = onCreateEventAt,
            )
        }
    }
}

/** All-day events pinned above the timed grid, mirroring real day/week views. */
@Composable
internal fun AllDayStrip(
    events: List<Event>,
    sourceColors: Map<String, Int>,
    onOpenEvent: (Event) -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(color = MaterialTheme.colorScheme.surface, modifier = modifier.fillMaxWidth()) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            events.forEach { event ->
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = if (event.status == "cancelled") Color(0xFFE8E9ED) else calendarSourceColor(event.source_app, sourceColors).copy(alpha = 0.18f),
                    modifier = Modifier.fillMaxWidth()
                        .clickable { onOpenEvent(event) }
                        .testTag("all_day_event_${event.event_id}"),
                ) {
                    Text(
                        if (event.status == "cancelled") "Cancelled · ${event.title}" else event.title,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    )
                }
            }
        }
    }
}

internal data class DayEventLayout(
    val event: Event,
    val lane: Int,
    val laneCount: Int,
)

/** A real calendar canvas: minute offset, duration height, and overlap lanes are
 * derived from the canonical event timestamps rather than from list order. */
@Composable
internal fun DayTimeline(
    display: CalendarDisplayPolicy,
    events: List<Event>,
    sourceColors: Map<String, Int>,
    now: Long,
    showNowLine: Boolean = true,
    dayStartMillis: Long = 0L,
    modifier: Modifier = Modifier,
    onOpenEvent: (Event) -> Unit,
    onTapSlot: (Long) -> Unit = {},
) {
    val layouts = remember(events) { layoutEvents(events) }
    val dayStart = FIRST_HOUR * 60
    val canvasHeight = ((LAST_HOUR - FIRST_HOUR) * HOUR_HEIGHT_DP).dp
    BoxWithConstraints(modifier = modifier) {
        val availableWidth = maxWidth
        val scrollState = rememberScrollState()
        Box(
            Modifier.fillMaxWidth().verticalScroll(scrollState).height(canvasHeight)
                .pointerInput(dayStartMillis, display.timeZoneId) {
                    detectTapGestures { tapOffset ->
                        if (dayStartMillis <= 0L) return@detectTapGestures
                        val pxPerMinute = HOUR_HEIGHT_DP.dp.toPx() / 60f
                        val minutes = dayStart + (tapOffset.y / pxPerMinute).toInt()
                        val snapped = (minutes / 30) * 30
                        if (snapped in dayStart until LAST_HOUR * 60) {
                            onTapSlot(display.atMinute(display.date(dayStartMillis), snapped))
                        }
                    }
                },
        ) {
            Column(Modifier.fillMaxSize()) {
                (FIRST_HOUR until LAST_HOUR).forEach { hour ->
                    Row(Modifier.fillMaxWidth().height(HOUR_HEIGHT_DP.dp), verticalAlignment = Alignment.Top) {
                        Text(
                            timelineHourLabel(hour),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.width(66.dp).padding(top = 2.dp),
                        )
                        Divider(color = HourLine, modifier = Modifier.weight(1f))
                    }
                }
            }
            layouts.forEach { layout ->
                val event = layout.event
                val range = display.rangeOnDay(event.start_time, event.end_time, display.date(dayStartMillis))
                    ?: return@forEach
                if (range.last <= dayStart) return@forEach
                val start = range.first.coerceAtLeast(dayStart)
                val end = range.last.coerceAtMost(LAST_HOUR * 60)
                val top = ((start - dayStart) * HOUR_HEIGHT_DP / 60f).dp
                val height = (((end - start).coerceAtLeast(30) * HOUR_HEIGHT_DP / 60f).coerceAtLeast(42f)).dp
                val laneWidth = (availableWidth - 78.dp - 14.dp) / layout.laneCount
                val x = 72.dp + laneWidth * layout.lane
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = when {
                        event.status == "cancelled" -> Color(0xFFE8E9ED)
                        event.temporal_state == "in_progress" -> Color(0xFFD8F2E8)
                        else -> calendarSourceColor(event.source_app, sourceColors).copy(alpha = 0.16f)
                    },
                    modifier = Modifier.offset(x = x, y = top).width(laneWidth - 5.dp).height(height)
                        .clickable { onOpenEvent(event) }
                        .semantics {
                            contentDescription = calendarSourceColorDescription(event.source_app, sourceColors)
                        }
                        .testTag("day_event_${event.event_id}"),
                ) {
                    Column(Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
                        Text(if (event.status == "cancelled") "Cancelled · ${event.title}" else event.title, fontWeight = FontWeight.SemiBold, maxLines = 1)
                        Text(
                            "${display.clock(event.start_time)} – ${display.clock(event.end_time)}" +
                                event.location.takeIf(String::isNotBlank)?.let { " · $it" }.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                }
            }
            val nowMinutes = display.minutes(now)
            if (showNowLine && nowMinutes in dayStart until LAST_HOUR * 60) {
                val y = ((nowMinutes - dayStart) * HOUR_HEIGHT_DP / 60f).dp
                Row(Modifier.offset(y = y).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.width(9.dp).height(9.dp).background(Color(0xFFD93025), CircleShape))
                    Divider(color = Color(0xFFD93025), modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

internal fun layoutEvents(events: List<Event>): List<DayEventLayout> {
    val sorted = events.sortedWith(compareBy<Event> { it.start_time }.thenBy { it.end_time })
    val lanes = mutableListOf<Long>()
    val result = mutableListOf<DayEventLayout>()
    sorted.forEach { event ->
        val lane = lanes.indexOfFirst { it <= event.start_time }.let { if (it < 0) { lanes.add(event.end_time); lanes.lastIndex } else { lanes[it] = event.end_time; it } }
        result += DayEventLayout(event, lane, 1)
    }
    val laneCount = lanes.size.coerceAtLeast(1)
    return result.map { it.copy(laneCount = laneCount) }
}

internal fun timelineHourLabel(hour: Int): String = "%02d:00".format(hour)
