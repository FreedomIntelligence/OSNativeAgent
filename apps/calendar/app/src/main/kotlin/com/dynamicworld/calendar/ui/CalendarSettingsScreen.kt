package com.dynamicworld.calendar.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Security
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.dynamicworld.calendar.database.entities.Event
import com.dynamicworld.calendar.database.entities.CalendarSource
import com.dynamicworld.calendar.database.entities.CalendarSourceCatalog
import com.dynamicworld.designsystem.WorldStatusPill
import com.dynamicworld.designsystem.WorldStatusTone
import com.dynamicworld.designsystem.WorldSurfaceCard

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun CalendarSettingsScreen(
    events: List<Event>,
    sources: List<CalendarSource>,
    defaultView: String = "schedule",
    weekStartSunday: Boolean = false,
    defaultReminder: Int = 10,
    onToggleSource: (String) -> Unit,
    onUpdateSource: (String, String, Int, Boolean) -> Unit,
    onCreateSource: (String, String, Int) -> Unit = { _, _, _ -> },
    onSetDefaultView: (String) -> Unit = {},
    onSetWeekStartSunday: (Boolean) -> Unit = {},
    onSetDefaultReminder: (Int) -> Unit = {},
    onNavigateBack: () -> Unit,
) {
    val context = LocalContext.current
    val calendarAccess = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_CALENDAR) == PackageManager.PERMISSION_GRANTED
    val notifications = Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    val eventCounts = events.groupingBy { CalendarSourceCatalog.idFor(it.source_app) }.eachCount()
    val pendingSync = events.count { it.sync_state != "synced" }
    var selectedSource by remember { mutableStateOf<CalendarSource?>(null) }
    var editedName by remember { mutableStateOf("") }
    var editedColor by remember { mutableIntStateOf(0) }
    var editedReminder by remember { mutableStateOf(true) }
    var showNewSource by remember { mutableStateOf(false) }

    fun openSourceEditor(source: CalendarSource) {
        selectedSource = source
        editedName = source.display_name
        editedColor = source.color_argb
        editedReminder = source.enable_reminder
    }

    Scaffold(
        modifier = Modifier.testTag("screen_calendar_settings"),
        containerColor = Color(0xFFF7F8FB),
        topBar = {
            Surface(color = MaterialTheme.colorScheme.surface, shadowElevation = 1.dp, modifier = Modifier.statusBarsPadding()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onNavigateBack, modifier = Modifier.testTag("btn_calendar_settings_back")) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                    Text("Calendar settings", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                }
            }
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                WorldSurfaceCard(Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(52.dp).background(Color(0xFFDCE8FF), RoundedCornerShape(16.dp)), contentAlignment = Alignment.Center) {
                            Icon(Icons.Default.CalendarMonth, contentDescription = null, tint = Color(0xFF315DAD))
                        }
                        Spacer(Modifier.size(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text("On-device calendar", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            Text("${events.size} events · ${sources.size} sources", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        WorldStatusPill(if (pendingSync == 0) "Synced" else "$pendingSync pending", if (pendingSync == 0) WorldStatusTone.SUCCESS else WorldStatusTone.WARNING)
                    }
                }
            }
            item { Text("Visible sources", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold) }
            sources.forEach { source ->
                item(key = source.source_id) {
                    val visible = source.visible
                    WorldSurfaceCard(
                        modifier = Modifier.fillMaxWidth().testTag("calendar_source_${source.source_id.replace(' ', '_')}"),
                        onClick = { openSourceEditor(source) },
                    ) {
                        Row(Modifier.padding(15.dp), verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(14.dp).background(Color(source.color_argb), CircleShape))
                            Spacer(Modifier.size(12.dp))
                            Column(Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(source.display_name, fontWeight = FontWeight.SemiBold)
                                    Spacer(Modifier.size(8.dp))
                                    WorldStatusPill(
                                        source.source_type.lowercase().replaceFirstChar { it.uppercase() },
                                        WorldStatusTone.NEUTRAL,
                                    )
                                }
                                Text(
                                    "${source.account_name} · ${eventCounts[source.source_id] ?: 0} events",
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.testTag("calendar_source_account_${source.source_id}"),
                                )
                            }
                            Switch(
                                checked = visible,
                                onCheckedChange = { onToggleSource(source.source_id) },
                                modifier = Modifier.testTag("calendar_source_visibility_${source.source_id}"),
                            )
                        }
                    }
                }
            }
            item {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surface,
                    modifier = Modifier.fillMaxWidth().testTag("btn_new_calendar_source"),
                    onClick = { showNewSource = true },
                ) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Add, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.size(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text("New calendar", fontWeight = FontWeight.SemiBold)
                            Text(
                                "Create a local calendar on this device",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
            item { Text("Defaults", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold) }
            item {
                WorldSurfaceCard(Modifier.fillMaxWidth().testTag("calendar_setting_default_view")) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Default view", fontWeight = FontWeight.SemiBold)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf("schedule" to "Schedule", "day" to "Day", "week" to "Week", "month" to "Month")
                                .forEach { (value, label) ->
                                    FilterChip(
                                        selected = defaultView == value,
                                        onClick = { onSetDefaultView(value) },
                                        label = { Text(label) },
                                        modifier = Modifier.weight(1f).testTag("default_view_$value"),
                                    )
                                }
                        }
                    }
                }
            }
            item {
                WorldSurfaceCard(Modifier.fillMaxWidth().testTag("calendar_setting_week_start")) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Week starts on", fontWeight = FontWeight.SemiBold)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(false to "Monday", true to "Sunday").forEach { (value, label) ->
                                FilterChip(
                                    selected = weekStartSunday == value,
                                    onClick = { onSetWeekStartSunday(value) },
                                    label = { Text(label) },
                                    modifier = Modifier.weight(1f).testTag("week_start_${if (value) "sunday" else "monday"}"),
                                )
                            }
                        }
                    }
                }
            }
            item {
                WorldSurfaceCard(Modifier.fillMaxWidth().testTag("calendar_setting_default_reminder")) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Default reminder", fontWeight = FontWeight.SemiBold)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(-1 to "None", 10 to "10 min", 30 to "30 min", 60 to "1 hour")
                                .forEach { (value, label) ->
                                    FilterChip(
                                        selected = defaultReminder == value,
                                        onClick = { onSetDefaultReminder(value) },
                                        label = { Text(label) },
                                        modifier = Modifier.weight(1f).testTag("default_reminder_${if (value < 0) "none" else value}"),
                                    )
                                }
                        }
                    }
                }
            }
            item { Text("Android access", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold) }
            item {
                CalendarSettingsRow(
                    icon = Icons.Default.Security,
                    title = "Calendar access",
                    detail = if (calendarAccess) "Read and write access granted" else "Permission required for system calendar projection",
                    status = if (calendarAccess) "Allowed" else "Review",
                    tone = if (calendarAccess) WorldStatusTone.SUCCESS else WorldStatusTone.WARNING,
                    tag = "calendar_setting_permission",
                    onClick = { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:${context.packageName}"))) },
                )
            }
            item {
                CalendarSettingsRow(
                    icon = Icons.Default.Notifications,
                    title = "Event notifications",
                    detail = if (notifications) "Alerts can appear in Android notifications" else "Notification permission is disabled",
                    status = if (notifications) "On" else "Off",
                    tone = if (notifications) WorldStatusTone.SUCCESS else WorldStatusTone.WARNING,
                    tag = "calendar_setting_notifications",
                    onClick = { context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)) },
                )
            }
            item {
                CalendarSettingsRow(
                    icon = Icons.Default.Schedule,
                    title = "Date, time and timezone",
                    detail = "Uses the Android system timezone for public calendar handoffs",
                    status = "System",
                    tone = WorldStatusTone.NEUTRAL,
                    tag = "calendar_setting_time",
                    onClick = { context.startActivity(Intent(Settings.ACTION_DATE_SETTINGS)) },
                )
            }
        }
    }

    selectedSource?.let { source ->
        AlertDialog(
            onDismissRequest = { selectedSource = null },
            title = { Text("Edit ${source.display_name}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Text(
                        source.account_name,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("calendar_source_editor_account"),
                    )
                    OutlinedTextField(
                        value = editedName,
                        onValueChange = { editedName = it.take(40) },
                        label = { Text("Calendar name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("input_calendar_source_name"),
                    )
                    Text("Color", style = MaterialTheme.typography.labelLarge)
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.testTag("calendar_source_color_palette"),
                    ) {
                        sourceColorPalette.forEach { colorArgb ->
                            Surface(
                                shape = CircleShape,
                                color = Color(colorArgb),
                                border = if (editedColor == colorArgb) {
                                    androidx.compose.foundation.BorderStroke(3.dp, MaterialTheme.colorScheme.onSurface)
                                } else null,
                                modifier = Modifier.size(38.dp).testTag("calendar_source_color_${colorArgb.toUInt().toString(16)}"),
                                onClick = { editedColor = colorArgb },
                            ) {}
                        }
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().testTag("calendar_source_reminder_row"),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Reminders", style = MaterialTheme.typography.labelLarge)
                            Text(
                                "Allow notifications for events in this calendar",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = editedReminder,
                            onCheckedChange = { editedReminder = it },
                            modifier = Modifier.testTag("calendar_source_reminder_toggle"),
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = editedName.isNotBlank(),
                    onClick = {
                        onUpdateSource(source.source_id, editedName, editedColor, editedReminder)
                        selectedSource = null
                    },
                    modifier = Modifier.testTag("btn_save_calendar_source"),
                ) { Text("Save") }
            },
            dismissButton = {
                TextButton(
                    onClick = { selectedSource = null },
                    modifier = Modifier.testTag("btn_cancel_calendar_source"),
                ) { Text("Cancel") }
            },
            modifier = Modifier.semantics { testTagsAsResourceId = true }
                .testTag("calendar_source_editor"),
        )
    }

    if (showNewSource) {
        var newName by remember { mutableStateOf("") }
        var newColor by remember { mutableIntStateOf(sourceColorPalette.first()) }
        val derivedId = newName.trim().lowercase()
            .replace(Regex("[^a-z0-9]+"), "_").trim('_')
        val duplicate = derivedId.isNotBlank() && sources.any { it.source_id == derivedId }
        AlertDialog(
            onDismissRequest = { showNewSource = false },
            title = { Text("New calendar") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    OutlinedTextField(
                        value = newName,
                        onValueChange = { newName = it.take(40) },
                        label = { Text("Calendar name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("input_new_calendar_source_name"),
                    )
                    if (duplicate) {
                        Text(
                            "A calendar with this name already exists.",
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.testTag("new_calendar_source_error"),
                        )
                    }
                    Text("Color", style = MaterialTheme.typography.labelLarge)
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        sourceColorPalette.forEach { colorArgb ->
                            Surface(
                                shape = CircleShape,
                                color = Color(colorArgb),
                                border = if (newColor == colorArgb) {
                                    androidx.compose.foundation.BorderStroke(3.dp, MaterialTheme.colorScheme.onSurface)
                                } else null,
                                modifier = Modifier.size(38.dp).testTag("new_calendar_source_color_${colorArgb.toUInt().toString(16)}"),
                                onClick = { newColor = colorArgb },
                            ) {}
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = newName.isNotBlank() && !duplicate,
                    onClick = {
                        onCreateSource(newName.trim(), newName.trim(), newColor)
                        showNewSource = false
                    },
                    modifier = Modifier.testTag("btn_create_calendar_source"),
                ) { Text("Create") }
            },
            dismissButton = {
                TextButton(
                    onClick = { showNewSource = false },
                    modifier = Modifier.testTag("btn_cancel_new_calendar_source"),
                ) { Text("Cancel") }
            },
            modifier = Modifier.semantics { testTagsAsResourceId = true }
                .testTag("new_calendar_source_dialog"),
        )
    }
}

private val sourceColorPalette = listOf(
    0xFF315DAD.toInt(),
    0xFF1E8E5A.toInt(),
    0xFFD56A10.toInt(),
    0xFF8E4EC6.toInt(),
    0xFFC23B62.toInt(),
    0xFF00838F.toInt(),
)

@Composable
private fun CalendarSettingsRow(
    icon: ImageVector,
    title: String,
    detail: String,
    status: String,
    tone: WorldStatusTone,
    tag: String,
    onClick: () -> Unit,
) {
    Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxWidth().testTag(tag), onClick = onClick) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.size(12.dp))
            Column(Modifier.weight(1f)) {
                Text(title, fontWeight = FontWeight.SemiBold)
                Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Column(horizontalAlignment = Alignment.End) {
                WorldStatusPill(status, tone)
                Icon(Icons.Default.ChevronRight, contentDescription = null, modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
