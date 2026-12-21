package com.dynamicworld.calendar.ui

import com.dynamicworld.calendar.domain.matchesKeywordSearch

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.FilterChip
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.dynamicworld.calendar.database.entities.Event
import com.dynamicworld.calendar.domain.CalendarEditorPolicy

private enum class SearchScope(val label: String) {
    ALL("All"), UPCOMING("Upcoming"), CANCELLED("Cancelled")
}

/**
 * Calendar-wide search is a real product surface rather than a filter hidden
 * inside the agenda. It keeps date/source/status context in every result and
 * resolves by stable event id when opening the detail page.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CalendarSearchScreen(
    events: List<Event>,
    sourceNames: Map<String, String> = emptyMap(),
    onNavigateBack: () -> Unit,
    onOpenEvent: (Event) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var scope by remember { mutableStateOf(SearchScope.ALL) }
    val matches = events.filter { event ->
        val queryMatches = event.matchesKeywordSearch(query)
        val scopeMatches = when (scope) {
            SearchScope.ALL -> true
            SearchScope.UPCOMING -> event.status != "cancelled" && event.temporal_state != "completed"
            SearchScope.CANCELLED -> event.status == "cancelled"
        }
        queryMatches && scopeMatches
    }.sortedBy(Event::start_time)

    Scaffold(
        modifier = Modifier.testTag("screen_calendar_search"),
        containerColor = Color(0xFFF7F8FB),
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
                    IconButton(onClick = onNavigateBack, modifier = Modifier.testTag("btn_calendar_search_back")) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                    Column(Modifier.weight(1f)) {
                        Text("Search calendar", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                        Text(
                            if (query.isBlank()) "Search titles, people, places, or notes"
                            else "${matches.size} result${if (matches.size == 1) "" else "s"}",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Icon(Icons.Default.Search, contentDescription = null, tint = Color(0xFF315DAD), modifier = Modifier.padding(10.dp).size(22.dp))
                }
            }
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(0.dp),
        ) {
            item {
                TextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text("Search events") },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    colors = TextFieldDefaults.colors(
                        focusedContainerColor = Color(0xFFEFF1F5),
                        unfocusedContainerColor = Color(0xFFEFF1F5),
                        focusedIndicatorColor = Color.Transparent,
                        unfocusedIndicatorColor = Color.Transparent,
                    ),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp)
                        .testTag("input_calendar_search_route"),
                )
            }
            item {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SearchScope.values().forEach { option ->
                        FilterChip(
                            selected = scope == option,
                            onClick = { scope = option },
                            label = { Text(option.label) },
                            modifier = Modifier.testTag("calendar_search_scope_${option.name.lowercase()}"),
                        )
                    }
                }
            }
            if (matches.isEmpty()) {
                item {
                    Column(
                        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 44.dp)
                            .testTag("calendar_search_empty"),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(if (query.isBlank()) "No events in this view" else "No matching events", fontWeight = FontWeight.SemiBold)
                        Text(
                            if (query.isBlank()) "Try another calendar scope." else "Try a title, person, place, or note.",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                // Fallback (guidelines §5): never leave a dead-end empty page —
                // recommend the next upcoming events when a query matches nothing.
                if (query.isNotBlank()) {
                    val fallback = events
                        .filter { it.status != "cancelled" && it.temporal_state != "completed" }
                        .sortedBy(Event::start_time)
                        .take(5)
                    if (fallback.isNotEmpty()) {
                        item {
                            Text(
                                "Coming up instead",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp)
                                    .testTag("calendar_search_fallback_header"),
                            )
                        }
                        items(fallback, key = { "fallback_${it.event_id}" }) { event ->
                            SearchResultRow(event = event, sourceNames = sourceNames, onOpen = { onOpenEvent(event) })
                        }
                    }
                }
            } else {
                items(matches, key = { it.event_id }) { event ->
                    SearchResultRow(event = event, sourceNames = sourceNames, onOpen = { onOpenEvent(event) })
                }
            }
        }
    }
}

@Composable
private fun SearchResultRow(event: Event, sourceNames: Map<String, String>, onOpen: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onOpen).testTag("calendar_search_result_${event.event_id}")
            .padding(horizontal = 20.dp, vertical = 14.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Column(Modifier.width(70.dp)) {
            Text(CalendarEditorPolicy.timeInput(event.start_time), fontWeight = FontWeight.SemiBold)
            Text(CalendarEditorPolicy.dateSection(event.start_time), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelSmall)
        }
        Column(Modifier.weight(1f)) {
            Text(event.title, fontWeight = FontWeight.SemiBold)
            val context = listOfNotNull(
                event.location.takeIf { it.isNotBlank() },
                calendarSourceDisplayName(event.source_app, event.calendar_name, sourceNames),
                event.status.takeIf { it != "confirmed" }?.replace('_', ' '),
            ).joinToString(" · ")
            if (context.isNotBlank()) Text(context, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
    }
}
