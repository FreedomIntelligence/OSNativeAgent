package com.dynamicworld.calendar.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

internal val CALENDAR_VIEW_OPTIONS = listOf(
    "schedule" to "Schedule",
    "day" to "Day",
    "week" to "Week",
    "month" to "Month",
)

/** Day/week/month/agenda switcher shared by the four calendar views. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CalendarViewSwitcher(
    current: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface)
            .padding(horizontal = 20.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        CALENDAR_VIEW_OPTIONS.forEach { (value, label) ->
            FilterChip(
                selected = current == value,
                onClick = { if (current != value) onSelect(value) },
                label = { Text(label) },
                modifier = Modifier.weight(1f).testTag("view_switch_$value"),
            )
        }
    }
}
