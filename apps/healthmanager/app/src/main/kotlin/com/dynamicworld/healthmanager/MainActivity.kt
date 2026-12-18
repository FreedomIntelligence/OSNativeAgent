package com.dynamicworld.healthmanager

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Divider
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.lightColorScheme
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.MonitorHeart
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Assessment
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.dynamicworld.healthmanager.database.CareContact
import com.dynamicworld.healthmanager.database.HealthDatabase
import com.dynamicworld.healthmanager.database.HealthEvent
import com.dynamicworld.healthmanager.database.HealthProfile
import com.dynamicworld.healthmanager.database.HealthSummary
import com.dynamicworld.healthmanager.database.Medication
import com.dynamicworld.healthmanager.database.MedicationEvent
import com.dynamicworld.healthmanager.database.ShareReceipt
import com.dynamicworld.healthmanager.database.SyncState
import com.dynamicworld.healthmanager.database.VitalReading
import com.dynamicworld.healthmanager.domain.HealthReadingTimePolicy
import com.dynamicworld.healthmanager.ui.HealthUiState
import com.dynamicworld.healthmanager.ui.HealthViewModel
import com.dynamicworld.systemstate.AndroidSystemState
import com.dynamicworld.designsystem.WorldNoticeCard
import com.dynamicworld.designsystem.WorldStatusTone
import org.json.JSONObject

private val PageBackground = Color(0xFFF4F7F4)
private val Ink = Color(0xFF17211B)
private val Muted = Color(0xFF637066)
private val HealthGreen = Color(0xFF177245)
private val SoftGreen = Color(0xFFE8F4EC)
private val SoftBlue = Color(0xFFEAF1FA)
private val SoftAmber = Color(0xFFFFF3DA)
private val SoftRed = Color(0xFFFCE9E7)
private val CardShape = RoundedCornerShape(8.dp)
private val PillShape = RoundedCornerShape(999.dp)
private val HealthColorScheme = lightColorScheme(
    primary = HealthGreen,
    onPrimary = Color.White,
    primaryContainer = SoftGreen,
    onPrimaryContainer = HealthGreen,
    secondary = HealthGreen,
    onSecondary = Color.White,
    secondaryContainer = SoftGreen,
    onSecondaryContainer = HealthGreen,
    tertiary = Color(0xFF365E83),
    tertiaryContainer = SoftBlue,
    onTertiaryContainer = Color(0xFF365E83),
    background = PageBackground,
    surface = Color.White,
    onSurface = Ink,
    surfaceVariant = Color(0xFFF8FAF8),
    onSurfaceVariant = Muted,
    outline = Color(0xFFCCD6CF)
)
private data class VitalTypeOption(val type: String, val label: String)
private data class HealthDestination(val screen: String, val label: String, val icon: ImageVector)

private val VitalTypeOptions = listOf(
    VitalTypeOption("weight", "Weight"),
    VitalTypeOption("blood_pressure", "Blood pressure"),
    VitalTypeOption("heart_rate", "Heart rate"),
    VitalTypeOption("steps", "Steps"),
    VitalTypeOption("sleep", "Sleep")
)

private val HealthDestinations = listOf(
    HealthDestination("dashboard", "Today", Icons.Default.Home),
    HealthDestination("vitals", "Vitals", Icons.Default.MonitorHeart),
    HealthDestination("profile", "Profile", Icons.Default.Person),
    HealthDestination("summary", "Share", Icons.Default.Share),
    HealthDestination("report", "Report", Icons.Default.Assessment),
)

class MainActivity : ComponentActivity() {
    @OptIn(ExperimentalComposeUiApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = HealthColorScheme) {
                Surface(
                    modifier = Modifier
                        .fillMaxSize()
                        .semantics { testTagsAsResourceId = true },
                    color = PageBackground
                ) {
                    HealthManagerApp()
                }
            }
        }
    }
}

@Composable
fun HealthManagerApp() {
    val context = LocalContext.current
    val application = context.applicationContext as android.app.Application
    val database = remember { HealthDatabase.getDatabase(context) }
    val viewModel: HealthViewModel = androidx.lifecycle.viewmodel.compose.viewModel(
        factory = object : androidx.lifecycle.ViewModelProvider.Factory {
            override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T {
                @Suppress("UNCHECKED_CAST")
                return HealthViewModel(application, database) as T
            }
        },
    )
    val uiState by viewModel.uiState.collectAsState()
    val systemState by viewModel.systemState.collectAsState()
    val lifecycleOwner = androidx.compose.ui.platform.LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) viewModel.refresh()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val currentScreen = when (uiState.currentScreen) {
        "vitals" -> "vitals"
        "profile" -> "profile"
        "summary" -> "summary"
        "report" -> "report"
        else -> "dashboard"
    }
    var selectedVitalHandle by remember { mutableStateOf<String?>(null) }
    var selectedMedicationHandle by remember { mutableStateOf<String?>(null) }
    var showDevices by remember { mutableStateOf(false) }
    val selectedVital = selectedVitalHandle?.let { handle ->
        uiState.vitals.firstOrNull { it.stableUiHandle() == handle }
    }
    val selectedMedication = selectedMedicationHandle?.let { handle ->
        uiState.medications.firstOrNull { it.handle == handle }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            modifier = Modifier.padding(top = if (systemState.networkAvailable) 0.dp else 96.dp),
            containerColor = PageBackground,
            bottomBar = {
                if (selectedVital == null && selectedMedication == null && !showDevices) {
                    BottomNav(currentScreen = currentScreen, onNavigate = viewModel::navigate)
                }
            }
        ) { innerPadding ->
            when {
                selectedVital != null -> VitalDetailScreen(
                    vital = selectedVital,
                    related = uiState.vitals.filter { it.type == selectedVital.type },
                    innerPadding = innerPadding,
                    onBack = { selectedVitalHandle = null },
                    actionError = uiState.readingActionError,
                    onCorrect = { value, unit, notes ->
                        viewModel.correctVitalReading(selectedVital.handle, value, unit, notes)
                    },
                    onDelete = {
                        viewModel.deleteVitalReading(selectedVital.handle)
                        selectedVitalHandle = null
                    },
                )
                selectedMedication != null -> MedicationDetailScreen(
                    medication = selectedMedication,
                    events = uiState.medicationEvents.filter { it.medication_handle == selectedMedication.handle },
                    innerPadding = innerPadding,
                    onBack = { selectedMedicationHandle = null },
                    onTaken = { viewModel.recordMedicationTaken(selectedMedication.handle) },
                    onRequestRefill = { viewModel.requestMedicationRefill(selectedMedication.handle) },
                    onAddSupply = { viewModel.confirmMedicationRefill(selectedMedication.handle) },
                )
                showDevices -> DevicesAndSourcesScreen(
                    uiState = uiState,
                    innerPadding = innerPadding,
                    onBack = { showDevices = false },
                    onConsent = { viewModel.setConsent("wearable", it) },
                    onConnection = viewModel::setWearableConnection,
                    onSync = viewModel::retryWearableSync,
                )
                currentScreen == "vitals" -> RecordsScreen(
                    uiState,
                    viewModel,
                    innerPadding,
                    onOpenVital = { selectedVitalHandle = it.stableUiHandle() },
                )
                currentScreen == "profile" -> ProfileScreen(uiState, viewModel, innerPadding)
                currentScreen == "summary" -> ShareScreen(uiState, viewModel, innerPadding)
                currentScreen == "report" -> HealthReportScreen(
                    uiState = uiState,
                    innerPadding = innerPadding,
                    onOpenShare = { viewModel.navigate("summary") },
                )
                else -> HealthHomeScreen(
                    uiState,
                    viewModel,
                    systemState,
                    innerPadding,
                    onOpenMedication = { selectedMedicationHandle = it.handle },
                    onOpenDevices = { showDevices = true },
                )
            }
        }

        AnimatedVisibility(
            visible = !systemState.networkAvailable,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .testTag("overlay_no_network")
        ) {
            HealthOfflineBanner()
        }
    }
}

@Composable
private fun HealthReportScreen(
    uiState: HealthUiState,
    innerPadding: PaddingValues,
    onOpenShare: () -> Unit,
) {
    val byType = uiState.vitals.groupBy { it.type }
    val sources = uiState.vitals.groupingBy { it.source.ifBlank { "unknown" } }.eachCount()
    val elevated = uiState.vitals.count { it.severity !in setOf("normal", "info") }
    val latestTimestamp = uiState.vitals.maxOfOrNull { it.timestamp }
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(innerPadding).testTag("screen_health_report"),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { PageTitle("Health report", "An on-device review of coverage, trends, and data provenance") }
        item {
            Card(shape = RoundedCornerShape(20.dp), colors = CardDefaults.cardColors(containerColor = Color.White)) {
                Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                    ReportMetric("Readings", uiState.vitals.size.toString(), HealthGreen)
                    ReportMetric("Sources", sources.size.toString(), Color(0xFF365E83))
                    ReportMetric("Flagged", elevated.toString(), if (elevated > 0) Color(0xFF9A3412) else HealthGreen)
                }
            }
        }
        item {
            WorldNoticeCard(
                title = "Review, not diagnosis",
                body = "This report summarizes records stored by HealthManager. It preserves source and time, and does not infer a medical diagnosis.",
                tone = WorldStatusTone.INFO,
            )
        }
        item { CareSectionTitle("Recorded trends") }
        if (byType.isEmpty()) {
            item {
                Card(shape = CardShape, colors = CardDefaults.cardColors(containerColor = Color.White)) {
                    Text("Log readings to build a report.", modifier = Modifier.padding(18.dp), color = Muted)
                }
            }
        } else {
            items(byType.toSortedMap().toList(), key = { it.first }) { (type, readings) ->
                HealthReportTrend(type, readings.sortedBy(VitalReading::timestamp))
            }
        }
        item { CareSectionTitle("Data sources") }
        item {
            Card(shape = CardShape, colors = CardDefaults.cardColors(containerColor = Color.White)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (sources.isEmpty()) Text("No sources recorded", color = Muted)
                    sources.toSortedMap().forEach { (source, count) ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Column {
                                Text(source.readableSource(), fontWeight = FontWeight.SemiBold, color = Ink)
                                Text(if (source == "manual") "Entered in this app" else "Preserved from the originating connector", color = Muted, fontSize = 12.sp)
                            }
                            StatusPill("$count records", SoftBlue, Color(0xFF365E83))
                        }
                    }
                    Divider()
                    DetailLine("Latest record", latestTimestamp?.let(HealthReadingTimePolicy::dateTime) ?: "—")
                    DetailLine("Wearable sync", uiState.syncState.last_sync_status.replace('_', ' ').replaceFirstChar { it.uppercase() })
                    DetailLine("Pending imports", uiState.syncState.pending_readings_count.toString())
                }
            }
        }
        item { CareSectionTitle("Sharing boundary") }
        item {
            Card(shape = CardShape, colors = CardDefaults.cardColors(containerColor = SoftGreen)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    Text("Nothing here is shared automatically", fontWeight = FontWeight.SemiBold, color = Ink)
                    Text(
                        "Generated summaries: ${uiState.summaries.size} · share receipts: ${uiState.receipts.size}. Use Share to select fields, range, recipient, and consent.",
                        color = Muted,
                    )
                }
            }
        }
        item {
            Button(
                onClick = onOpenShare,
                colors = ButtonDefaults.buttonColors(containerColor = HealthGreen),
                modifier = Modifier.fillMaxWidth().testTag("btn_report_share_options"),
            ) {
                Text("Review sharing options")
            }
        }
    }
}

@Composable
private fun HealthReportTrend(type: String, readings: List<VitalReading>) {
    val values = readings.mapNotNull(::vitalNumericValue)
    val chartSummary = if (values.isEmpty()) {
        "${type.readableVitalType()} trend: no numeric readings"
    } else {
        "${type.readableVitalType()} trend: ${values.size} readings, range ${"%.1f".format(values.minOrNull())} to ${"%.1f".format(values.maxOrNull())}; latest ${readings.lastOrNull()?.let(::vitalValue) ?: "unknown"}"
    }
    Card(
        modifier = Modifier.fillMaxWidth().testTag("report_trend_$type"),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = Color.White),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Column {
                    Text(type.readableVitalType(), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = Ink)
                    Text("${readings.size} readings", color = Muted, fontSize = 12.sp)
                }
                Text(readings.lastOrNull()?.let(::vitalValue) ?: "—", style = MaterialTheme.typography.titleLarge, color = HealthGreen)
            }
            if (values.size >= 2) {
                Canvas(
                    Modifier
                        .fillMaxWidth()
                        .height(70.dp)
                        .semantics { contentDescription = chartSummary }
                        .testTag("report_chart_$type"),
                ) {
                    val min = values.minOrNull() ?: 0.0
                    val max = values.maxOrNull() ?: min
                    val range = (max - min).takeIf { it > 0.0 } ?: 1.0
                    val step = size.width / (values.size - 1).coerceAtLeast(1)
                    values.zipWithNext().forEachIndexed { index, (a, b) ->
                        val y1 = size.height - (((a - min) / range) * size.height * 0.76 + size.height * 0.12).toFloat()
                        val y2 = size.height - (((b - min) / range) * size.height * 0.76 + size.height * 0.12).toFloat()
                        drawLine(HealthGreen, Offset(index * step, y1), Offset((index + 1) * step, y2), strokeWidth = 6f, cap = StrokeCap.Round)
                    }
                }
                Text(
                    chartSummary,
                    color = Muted,
                    fontSize = 12.sp,
                    modifier = Modifier.testTag("report_chart_summary_$type"),
                )
            } else {
                Text("A trend line appears after a second numeric reading.", color = Muted, fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun ReportMetric(label: String, value: String, color: Color) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold, color = color)
        Text(label, color = Muted, fontSize = 12.sp)
    }
}

@Composable
private fun BottomNav(currentScreen: String, onNavigate: (String) -> Unit) {
    NavigationBar(containerColor = Color.White, tonalElevation = 2.dp) {
        HealthDestinations.forEach { destination ->
            NavigationBarItem(
                selected = currentScreen == destination.screen,
                onClick = { onNavigate(destination.screen) },
                icon = { androidx.compose.material3.Icon(destination.icon, contentDescription = destination.label) },
                label = { Text(destination.label) },
                colors = NavigationBarItemDefaults.colors(
                    selectedIconColor = HealthGreen,
                    selectedTextColor = HealthGreen,
                    unselectedIconColor = Color(0xFF5F6661),
                    unselectedTextColor = Color(0xFF5F6661),
                    indicatorColor = SoftGreen
                ),
                modifier = Modifier.testTag("tab_${destination.screen}")
            )
        }
    }
}

@Composable
private fun HealthHomeScreen(
    uiState: HealthUiState,
    viewModel: HealthViewModel,
    systemState: AndroidSystemState,
    innerPadding: PaddingValues,
    onOpenMedication: (Medication) -> Unit,
    onOpenDevices: () -> Unit,
) {
    val latestEvent = uiState.healthEvents.firstOrNull { !it.acknowledged }
        ?: uiState.healthEvents.firstOrNull()

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(innerPadding)
            .testTag("screen_dashboard"),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            HomeHeader(uiState, systemState)
        }
        item {
            TodayMetricMosaic(
                vitals = uiState.vitals,
                profile = uiState.profile,
                medication = uiState.medications.firstOrNull(),
                syncState = uiState.syncState,
                onOpenVitals = { viewModel.navigate("vitals") },
                onOpenMedication = onOpenMedication,
                onOpenDevices = onOpenDevices,
            )
        }
        if (latestEvent != null && !latestEvent.acknowledged) {
            item {
                CompactHealthAttentionRow(
                    event = latestEvent,
                    affectedReading = uiState.vitals.firstOrNull { it.handle == latestEvent.source_handle },
                    medication = uiState.medications.firstOrNull().takeIf {
                        latestEvent.event_type == "medication_missed" || latestEvent.event_type == "medication_due"
                    },
                    focusActive = systemState.focusActive,
                    onOpen = {
                        if (latestEvent.event_type.startsWith("medication")) {
                            uiState.medications.firstOrNull()?.let(onOpenMedication)
                        } else {
                            viewModel.navigate("vitals")
                        }
                    },
                    onAck = { viewModel.acknowledgeEvent(latestEvent.handle) },
                )
            }
        }
        item {
            TodayTrendCard(
                readings = uiState.vitals
                    .filter { it.type == "blood_pressure" }
                    .sortedByDescending(VitalReading::timestamp)
                    .take(7),
                onOpen = { viewModel.navigate("vitals") },
            )
        }
        item {
            CareSectionTitle("Today reminders")
        }
        items(uiState.medications) { medication ->
            MedicationCard(
                medication = medication,
                lastEvent = uiState.medicationEvents.firstOrNull { it.medication_handle == medication.handle },
                reminderSet = uiState.medicationEvents.any { it.medication_handle == medication.handle && it.operation == "reminder_only" && it.status == "scheduled" },
                refillReminderSet = uiState.medicationEvents.any { it.medication_handle == medication.handle && it.operation == "refill_reminder" && it.status == "scheduled" },
                focusActive = systemState.focusActive,
                onReminder = { viewModel.createMedicationReminder(medication.handle, "normal") },
                onSilentReminder = { viewModel.createMedicationReminder(medication.handle, "silent") },
                onRefillReminder = { viewModel.createRefillReminder(medication.handle) },
                onOpen = { onOpenMedication(medication) },
            )
        }
        item {
            SyncCard(
                syncState = uiState.syncState,
                onRetrySync = { viewModel.retryWearableSync() },
                onOpenDevices = onOpenDevices,
            )
        }
        if (uiState.medicationEvents.isNotEmpty()) {
            item {
                CareSectionTitle("Recent reminders")
            }
            items(uiState.medicationEvents.take(3)) { event ->
                MedicationEventRow(event)
            }
        }
        item {
            Spacer(modifier = Modifier.height(4.dp))
        }
    }
}

@Composable
private fun HomeHeader(uiState: HealthUiState, systemState: AndroidSystemState) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("Today", fontSize = 30.sp, fontWeight = FontWeight.Bold, color = Ink)
                Text("Your health at a glance", fontSize = 14.sp, color = Muted)
            }
            StatusPill(
                text = if (systemState.focusActive) "Focus on" else "On device",
                color = if (systemState.focusActive) SoftAmber else SoftGreen,
                textColor = if (systemState.focusActive) Color(0xFF7A4A00) else HealthGreen,
                tag = "text_focus_mode"
            )
        }
        Text(
            when {
                uiState.syncState.last_sync_status == "success" -> "Wearable data is up to date"
                uiState.syncState.last_sync_status == "failed" -> "Some wearable readings are waiting to sync"
                else -> "Health records stay on this device"
            },
            color = Muted,
            fontSize = 13.sp,
            modifier = Modifier.testTag("text_health_sync_summary")
        )
    }
}

@Composable
private fun TodayMetricMosaic(
    vitals: List<VitalReading>,
    profile: HealthProfile?,
    medication: Medication?,
    syncState: SyncState,
    onOpenVitals: () -> Unit,
    onOpenMedication: (Medication) -> Unit,
    onOpenDevices: () -> Unit,
) {
    val latestByType = remember(vitals) {
        vitals.groupBy(VitalReading::type).mapValues { (_, rows) -> rows.maxBy(VitalReading::timestamp) }
    }
    val bp = latestByType["blood_pressure"]
    val heartRate = latestByType["heart_rate"]
    val steps = latestByType["steps"]
    val sleep = latestByType["sleep"]
    Column(
        modifier = Modifier.testTag("card_today_summary"),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TodayMetricTile(
                title = "Blood pressure",
                value = bp?.let(::vitalValue)?.removeSuffix(" mmHg") ?: "—",
                unit = if (bp == null) "No reading" else "mmHg",
                detail = bp?.let {
                    "${it.source.readableSource()} · ${it.severity.readableSeverity()}"
                } ?: "Add or sync",
                accent = if (bp?.severity in setOf("elevated", "high", "critical")) Color(0xFFC94B28) else HealthGreen,
                background = if (bp?.severity in setOf("elevated", "high", "critical")) SoftRed else SoftBlue,
                tag = "metric_today_blood_pressure",
                modifier = Modifier.weight(1f),
                onClick = onOpenVitals,
            )
            TodayMetricTile(
                title = "Heart rate",
                value = heartRate?.let(::vitalValue)?.substringBefore(' ') ?: "—",
                unit = heartRate?.unit?.ifBlank { "bpm" } ?: "No reading",
                detail = heartRate?.source?.readableSource() ?: "Wearable metric",
                accent = Color(0xFFD34A67),
                background = Color(0xFFFFEEF2),
                tag = "metric_today_heart_rate",
                modifier = Modifier.weight(1f),
                onClick = onOpenVitals,
            )
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TodayMetricTile(
                title = if (steps != null) "Steps" else if (profile != null) "Weight" else "Steps",
                value = steps?.let(::vitalValue)?.substringBefore(' ')
                    ?: profile?.let { "${"%.0f".format(it.weight_kg)}" }
                    ?: "—",
                unit = if (steps != null) "steps" else if (profile != null) "kg profile" else "No reading",
                detail = if (steps != null) "Today · ${steps.source.readableSource()}" else "Baseline profile",
                accent = Color(0xFF1879A8),
                background = Color(0xFFEAF6FB),
                tag = if (steps != null) "metric_today_steps" else if (profile != null) "metric_today_weight" else "metric_today_steps",
                modifier = Modifier.weight(1f),
                onClick = onOpenVitals,
            )
            TodayMetricTile(
                title = if (sleep != null) "Sleep" else "Next dose",
                value = sleep?.let(::vitalValue)?.substringBefore(' ')
                    ?: medication?.schedule.orEmpty().ifBlank { "—" },
                unit = sleep?.unit?.ifBlank { "hours" }
                    ?: medication?.dose.orEmpty().ifBlank { "No schedule" },
                detail = sleep?.source?.readableSource()
                    ?: medication?.name.orEmpty().ifBlank { "Not added" },
                accent = Color(0xFF6C55B5),
                background = Color(0xFFF1EEFF),
                tag = if (sleep != null) "metric_today_sleep" else "metric_today_medication",
                modifier = Modifier.weight(1f),
                onClick = {
                    if (sleep != null) onOpenVitals() else medication?.let(onOpenMedication)
                },
            )
        }
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = Color.White,
            onClick = onOpenDevices,
            modifier = Modifier.fillMaxWidth().testTag("today_source_status"),
        ) {
            Row(
                Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        if (syncState.wearable_connected) "Wearable" else "Wearable disconnected",
                        fontWeight = FontWeight.SemiBold,
                        color = Ink,
                    )
                    Text(
                        "${syncState.last_sync_status.readableSyncStatus()} · Source is shown for every reading",
                        color = Muted,
                        fontSize = 13.sp,
                    )
                }
                Spacer(Modifier.width(10.dp))
                Text("Sources ›", color = HealthGreen, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
            }
        }
    }
}

@Composable
private fun TodayMetricTile(
    title: String,
    value: String,
    unit: String,
    detail: String,
    accent: Color,
    background: Color,
    tag: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = background,
        onClick = onClick,
        modifier = modifier.height(128.dp).testTag(tag),
    ) {
        Column(
            Modifier.padding(14.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(title, color = Muted, fontSize = 13.sp)
            Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(
                    value,
                    color = accent,
                    fontSize = if (value.length > 6) 23.sp else 27.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                )
                Text(unit, color = Muted, fontSize = 11.sp, modifier = Modifier.padding(bottom = 3.dp))
            }
            Text(detail, color = Muted, fontSize = 11.sp, maxLines = 1)
        }
    }
}

@Composable
private fun CompactHealthAttentionRow(
    event: HealthEvent,
    affectedReading: VitalReading?,
    medication: Medication?,
    focusActive: Boolean,
    onOpen: () -> Unit,
    onAck: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = SoftAmber,
        modifier = Modifier.fillMaxWidth().testTag("card_pending_health_event_action"),
    ) {
        Row(
            Modifier.padding(start = 14.dp, top = 11.dp, end = 8.dp, bottom = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier.size(9.dp).background(Color(0xFFE08A19), PillShape),
            )
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(event.event_type.readableEventType(), fontWeight = FontWeight.SemiBold, color = Ink)
                Text(
                    affectedReading?.let { "${vitalValue(it)} · ${it.source.readableSource()}" }
                        ?: medication?.let { "${it.name} · ${it.schedule}" }
                        ?: event.severity.readableSeverity(),
                    color = Muted,
                    fontSize = 12.sp,
                    maxLines = 1,
                )
            }
            TextButton(onClick = onOpen, modifier = Modifier.testTag("btn_open_pending_health_event")) {
                Text(if (focusActive) "View" else "Open")
            }
            TextButton(onClick = onAck, modifier = Modifier.testTag("btn_ack_pending_health_event")) {
                Text("Done")
            }
        }
    }
}

@Composable
private fun TodayTrendCard(readings: List<VitalReading>, onOpen: () -> Unit) {
    val chronological = readings.sortedBy(VitalReading::timestamp)
    val values = chronological.mapNotNull(::vitalNumericValue)
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = Color.White,
        onClick = onOpen,
        modifier = Modifier.fillMaxWidth().testTag("today_trend_blood_pressure"),
    ) {
        Column(Modifier.padding(15.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Column {
                    Text("Blood pressure trend", fontWeight = FontWeight.SemiBold, color = Ink)
                    Text(
                        when (chronological.size) {
                            0 -> "No readings · systolic"
                            1 -> "1 reading · systolic"
                            else -> "Last ${chronological.size} readings · systolic"
                        },
                        color = Muted,
                        fontSize = 12.sp,
                        modifier = Modifier.testTag("today_blood_pressure_trend_count"),
                    )
                }
                Text("View ›", color = HealthGreen, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
            }
            HealthMetricLineChart(
                readings = chronological,
                modifier = Modifier.fillMaxWidth().height(78.dp).testTag("chart_blood_pressure_trend"),
            )
            Text(
                when {
                    values.size >= 2 -> "Range ${"%.0f".format(values.minOrNull())}–${"%.0f".format(values.maxOrNull())} mmHg · ${values.size} points"
                    values.size == 1 -> "One point · add another reading to compare"
                    else -> "No blood pressure readings"
                },
                color = Muted,
                fontSize = 12.sp,
            )
        }
    }
}

@Composable
private fun PendingEventActionCard(
    event: HealthEvent,
    medication: Medication?,
    focusActive: Boolean,
    onAck: () -> Unit,
    onReminder: (Medication) -> Unit
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("card_pending_health_event_action"),
        shape = CardShape,
        colors = CardDefaults.cardColors(containerColor = SoftAmber)
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.weight(1f)) {
                    Text("Action needed", fontWeight = FontWeight.SemiBold, fontSize = 18.sp, color = Ink)
                    Text(event.event_type.readableEventType(), color = Muted, fontSize = 14.sp)
                    Text("Severity: ${event.severity.readableSeverity()}", color = Muted, fontSize = 13.sp)
                }
                StatusPill(
                    text = if (focusActive) "Quiet" else "Open",
                    color = Color.White,
                    textColor = if (focusActive) Color(0xFF7A4A00) else HealthGreen
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(
                    onClick = onAck,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("btn_ack_pending_health_event")
                ) {
                    Text("Acknowledge")
                }
                if (medication != null) {
                    Button(
                        onClick = { onReminder(medication) },
                        colors = ButtonDefaults.buttonColors(containerColor = HealthGreen),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("btn_gentle_reminder_${medication.handle}")
                    ) {
                        Text(if (focusActive) "Silent reminder" else "Gentle reminder")
                    }
                }
            }
        }
    }
}

@Composable
private fun BloodPressureHeroCard(
    latest: VitalReading?,
    recent: List<VitalReading>,
    onViewVitals: () -> Unit,
) {
    val elevated = latest?.severity in setOf("elevated", "critical", "high")
    val critical = latest?.severity == "critical"
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("card_today_summary"),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = Color.White),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
    ) {
        Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top
            ) {
                Column(
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.weight(1f).padding(end = 10.dp),
                ) {
                    Text("Blood pressure", fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = Ink)
                    Text(
                        latest?.let { HealthReadingTimePolicy.dateTime(it.timestamp) } ?: "No readings yet",
                        color = Muted,
                        fontSize = 13.sp,
                    )
                }
                StatusPill(
                    text = if (critical) "Critical" else if (elevated) "Elevated" else if (latest == null) "No data" else "In range",
                    color = if (elevated) Color(0xFFFFD8CF) else SoftGreen,
                    textColor = if (elevated) Color(0xFF9A3412) else HealthGreen
                )
            }

            if (latest == null) {
                Text("Add a reading or sync a wearable to start a trend.", color = Muted)
            } else {
                Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        vitalValue(latest).removeSuffix(" mmHg"),
                        fontSize = 34.sp,
                        fontWeight = FontWeight.Bold,
                        color = Ink,
                        modifier = Modifier.testTag("text_latest_blood_pressure"),
                    )
                    Text("mmHg", color = Muted, fontSize = 14.sp, modifier = Modifier.padding(bottom = 5.dp))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    StatusPill(
                        text = latest.source.readableSource(),
                        color = if (latest.source in setOf("wearable", "wearable_sync")) SoftBlue else Color(0xFFF0F2F0),
                        textColor = if (latest.source in setOf("wearable", "wearable_sync")) Color(0xFF365E83) else Muted,
                        tag = "source_latest_${latest.handle}",
                    )
                    Text("Source is shown for every reading", color = Muted, fontSize = 12.sp)
                }
                BloodPressureSparkline(recent)
                if (elevated) {
                    Surface(color = SoftRed, shape = RoundedCornerShape(12.dp)) {
                        Text(
                            if (critical) {
                                "This reading is critically high. Follow your care plan and seek urgent help if advised."
                            } else {
                                "This reading is elevated. Recheck as directed in your care plan."
                            },
                            color = Color(0xFF8C2C18),
                            fontSize = 13.sp,
                            modifier = Modifier.padding(12.dp),
                        )
                    }
                }
            }
            TextButton(onClick = onViewVitals, modifier = Modifier.align(Alignment.End).testTag("btn_view_all_vitals")) {
                Text("View all readings")
            }
        }
    }
}

@Composable
private fun BloodPressureSparkline(readings: List<VitalReading>) {
    val values = readings.asReversed().mapNotNull(::vitalNumericValue)
    val sourceCounts = readings.groupingBy { it.source.readableSource() }.eachCount()
    val summary = if (values.isEmpty()) {
        "Blood pressure trend: no numeric readings"
    } else {
        "Blood pressure trend: ${values.size} readings, range ${"%.0f".format(values.minOrNull())} to ${"%.0f".format(values.maxOrNull())} mmHg; " +
            sourceCounts.entries.joinToString(", ") { "${it.value} ${it.key}" }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(62.dp)
                .semantics { contentDescription = summary }
                .testTag("chart_blood_pressure_trend")
        ) {
            drawLine(Color(0xFFE4E9E5), Offset(0f, size.height * 0.5f), Offset(size.width, size.height * 0.5f), 2f)
            if (values.size == 1) {
                drawCircle(HealthGreen, radius = 5.dp.toPx(), center = Offset(size.width / 2f, size.height / 2f))
            } else if (values.size > 1) {
                val low = values.minOrNull() ?: 0.0
                val high = values.maxOrNull() ?: low
                val range = (high - low).takeIf { it > 0.0 } ?: 1.0
                val points = values.mapIndexed { index, value ->
                    val x = size.width * index / (values.lastIndex.coerceAtLeast(1)).toFloat()
                    val y = size.height - (((value - low) / range).toFloat() * size.height * 0.72f + size.height * 0.14f)
                    Offset(x, y)
                }
                points.zipWithNext().forEach { (start, end) ->
                    drawLine(HealthGreen, start, end, 4f, cap = StrokeCap.Round)
                }
                points.forEach { point -> drawCircle(Color.White, 5.dp.toPx(), point); drawCircle(HealthGreen, 3.dp.toPx(), point) }
            }
        }
        Text(
            if (values.size <= 1) "Add more readings to see a trend" else summary.removePrefix("Blood pressure trend: "),
            color = Muted,
            fontSize = 12.sp,
        )
    }
}

@Composable
private fun MetricCards(
    latestVital: VitalReading?,
    medication: Medication?,
    event: HealthEvent?,
    syncState: SyncState,
    onRetrySync: () -> Unit
) {
    val syncNeedsRetry = syncState.pending_readings_count > 0 || syncState.last_sync_status == "failed"
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
            SmallMetricCard(
                title = "Latest vital",
                value = latestVital?.let { vitalValue(it) } ?: "None",
                detail = latestVital?.type?.readableVitalType() ?: "Not recorded",
                background = SoftBlue,
                modifier = Modifier.weight(1f)
            )
            SmallMetricCard(
                title = "Medication",
                value = medication?.schedule ?: "None",
                detail = medication?.name ?: "Not added",
                background = SoftGreen,
                modifier = Modifier.weight(1f)
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
            SmallMetricCard(
                title = "Pending",
                value = event?.let { if (it.acknowledged) "0" else "1" } ?: "0",
                detail = event?.event_type?.readableEventType() ?: "No new events",
                background = if (event != null && !event.acknowledged) SoftAmber else Color.White,
                modifier = Modifier.weight(1f)
            )
            SmallMetricCard(
                title = "Wearable",
                value = syncState.last_sync_status.readableSyncStatus(),
                detail = if (syncNeedsRetry) "Retry sync: ${syncState.pending_readings_count} pending" else "Ready",
                background = if (syncNeedsRetry) SoftAmber else Color.White,
                modifier = Modifier
                    .weight(1f)
                    .testTag("btn_retry_wearable_sync_summary")
                    .let { base -> if (syncNeedsRetry) base.clickable(onClick = onRetrySync) else base }
            )
        }
    }
}

@Composable
private fun MedicationQuickActionCard(
    medication: Medication?,
    reminderSet: Boolean = false,
    focusActive: Boolean,
    onReminder: (Medication) -> Unit,
    modifier: Modifier = Modifier
) {
    Card(
        modifier = modifier
            .height(128.dp)
            .then(
                medication?.let { Modifier.testTag("card_medication_quick_${it.handle}") } ?: Modifier
            ),
        shape = CardShape,
        colors = CardDefaults.cardColors(containerColor = SoftGreen)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(14.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Text("Medication", color = Muted, fontSize = 13.sp)
            Column(
                modifier = Modifier.weight(1f).padding(end = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(medication?.schedule ?: "None", color = Ink, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                Text(medication?.name ?: "Not added", color = Muted, fontSize = 12.sp)
            }
            if (medication != null) {
                Button(
                    onClick = { onReminder(medication) },
                    enabled = !reminderSet,
                    colors = ButtonDefaults.buttonColors(containerColor = HealthGreen),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(36.dp)
                        .testTag("btn_quick_gentle_reminder_${medication.handle}")
                ) {
                    Text(
                        if (reminderSet) "Reminder set" else if (focusActive) "Silent reminder" else "Gentle reminder",
                        fontSize = 13.sp
                    )
                }
            }
        }
    }
}

@Composable
private fun SmallMetricCard(
    title: String,
    value: String,
    detail: String,
    background: Color,
    modifier: Modifier = Modifier
) {
    Card(
        modifier = modifier.height(104.dp),
        shape = CardShape,
        colors = CardDefaults.cardColors(containerColor = background)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(14.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Text(title, color = Muted, fontSize = 13.sp)
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(value, color = Ink, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                Text(detail, color = Muted, fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun MedicationCard(
    medication: Medication,
    lastEvent: MedicationEvent?,
    reminderSet: Boolean,
    refillReminderSet: Boolean,
    focusActive: Boolean,
    onReminder: () -> Unit,
    onSilentReminder: () -> Unit,
    onRefillReminder: () -> Unit,
    onOpen: () -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .semantics {
                contentDescription = buildString {
                    append("${medication.name}, ${medication.dose}, ${medication.schedule}. ")
                    append("${medication.remaining_count} doses left. ")
                    append(if (focusActive) "Silent first reminder mode." else "Reminder mode.")
                    lastEvent?.let { append(" Last activity: ${it.event_type.readableEventType()}.") }
                }
            }
            .testTag("card_medication_${medication.handle}"),
        shape = CardShape,
        colors = CardDefaults.cardColors(containerColor = Color.White)
    ) {
    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(medication.name, fontWeight = FontWeight.SemiBold, fontSize = 18.sp, color = Ink)
                    Text("${medication.dose} | ${medication.schedule}", color = Muted, fontSize = 14.sp)
                }
                StatusPill(
                    text = if (focusActive) "Silent first" else "Reminder",
                    color = if (focusActive) SoftAmber else SoftGreen,
                    textColor = if (focusActive) Color(0xFF7A4A00) else HealthGreen
                )
            }
            Text("${medication.remaining_count} doses left", color = Muted, fontSize = 13.sp)
            if (lastEvent != null) {
                Text(
                    "Last reminder: ${lastEvent.event_type.readableEventType()}, ${lastEvent.notification_policy.readablePolicy()}",
                    color = Muted,
                    fontSize = 13.sp
                )
            }
            TextButton(
                onClick = onOpen,
                modifier = Modifier.fillMaxWidth().testTag("btn_medication_details_${medication.handle}"),
            ) {
                Text("View medication details")
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = onReminder,
                    enabled = !reminderSet,
                    modifier = Modifier.testTag("btn_reminder_${medication.handle}")
                ) {
                    Text(if (reminderSet) "Reminder set" else "Normal reminder")
                }
                Button(
                    onClick = onSilentReminder,
                    enabled = !reminderSet,
                    colors = ButtonDefaults.buttonColors(containerColor = HealthGreen),
                    modifier = Modifier.testTag("btn_silent_reminder_${medication.handle}")
                ) {
                    Text("Silent reminder")
                }
            }
            OutlinedButton(
                onClick = onRefillReminder,
                enabled = medication.active && !refillReminderSet,
                modifier = Modifier.fillMaxWidth().testTag("btn_refill_reminder_${medication.handle}"),
            ) {
                Text(if (refillReminderSet) "Refill reminder set" else "Refill reminder — no dose or stock change")
            }
        }
    }
}

@Composable
private fun EventCard(event: HealthEvent, onAck: () -> Unit) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("card_health_event_${event.handle}"),
        shape = CardShape,
        colors = CardDefaults.cardColors(containerColor = if (event.acknowledged) Color.White else SoftAmber)
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(event.event_type.readableEventType(), fontWeight = FontWeight.SemiBold, color = Ink)
                Text("Severity: ${event.severity.readableSeverity()}", color = Muted, fontSize = 13.sp)
                Text(if (event.acknowledged) "Acknowledged" else "Needs acknowledgement", color = Muted, fontSize = 13.sp)
            }
            OutlinedButton(onClick = onAck, modifier = Modifier.testTag("btn_ack_${event.handle}")) {
                Text("Acknowledge")
            }
        }
    }
}

@Composable
private fun SyncCard(syncState: SyncState, onRetrySync: () -> Unit, onOpenDevices: () -> Unit) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .semantics {
                contentDescription = buildString {
                    append("Wearable sync. ${syncState.last_sync_status.readableSyncStatus()}. ")
                    if (syncState.pending_readings_count > 0) append("${syncState.pending_readings_count} readings pending. ")
                    if (syncState.last_sync_error.isNotBlank()) append("Sync needs attention.")
                }
            },
        shape = CardShape,
        colors = CardDefaults.cardColors(containerColor = Color.White)
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.weight(1f)) {
                Text("Wearable sync", fontWeight = FontWeight.SemiBold, color = Ink)
                Text(
                    syncState.last_sync_error.readableSyncError().ifBlank {
                        if (syncState.pending_readings_count > 0) "${syncState.pending_readings_count} readings pending" else syncState.last_sync_status.readableSyncStatus()
                    },
                    color = Muted,
                    fontSize = 13.sp
                )
            }
            Column(horizontalAlignment = Alignment.End) {
                OutlinedButton(onClick = onRetrySync, modifier = Modifier.testTag("btn_retry_wearable_sync")) {
                    Text("Retry sync")
                }
                TextButton(onClick = onOpenDevices, modifier = Modifier.testTag("btn_open_devices_sources")) {
                    Text("Devices & sources")
                }
            }
        }
    }
}

@Composable
private fun RecordsScreen(
    uiState: HealthUiState,
    viewModel: HealthViewModel,
    innerPadding: PaddingValues,
    onOpenVital: (VitalReading) -> Unit,
) {
    val availableTypes = remember(uiState.vitals) {
        (listOf("blood_pressure") + uiState.vitals.map(VitalReading::type)).distinct()
    }
    var selectedType by remember { mutableStateOf("blood_pressure") }
    var selectedRange by remember { mutableStateOf("7d") }
    var selectedSource by remember { mutableStateOf("all") }
    var logExpanded by remember { mutableStateOf(false) }
    val latestTimestamp = uiState.vitals.maxOfOrNull(VitalReading::timestamp) ?: 0L
    val rangeStart = when (selectedRange) {
        "7d" -> latestTimestamp - 7L * 24L * 60L * 60L * 1000L
        "30d" -> latestTimestamp - 30L * 24L * 60L * 60L * 1000L
        else -> Long.MIN_VALUE
    }
    val filtered = uiState.vitals.filter { reading ->
        reading.type == selectedType &&
            reading.timestamp >= rangeStart &&
            when (selectedSource) {
                "wearable" -> reading.source in setOf("wearable", "wearable_sync")
                "manual" -> reading.source == "manual"
                else -> true
            }
    }.sortedByDescending(VitalReading::timestamp)
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(innerPadding)
            .testTag("screen_vitals"),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            PageTitle("Vitals", "Explore trends, ranges and source-owned readings")
        }
        item {
            VitalMetricSelector(
                types = availableTypes,
                selected = selectedType,
                onSelect = { selectedType = it },
            )
        }
        item {
            MetricHistoryCard(
                readings = filtered,
                selectedType = selectedType,
                selectedRange = selectedRange,
                selectedSource = selectedSource,
                allVitals = uiState.vitals,
                onRange = { selectedRange = it },
                onSource = { selectedSource = it },
            )
        }
        item {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CareSectionTitle("Recent readings")
                Text("${filtered.size} records", color = Muted, fontSize = 13.sp)
            }
        }
        if (filtered.isEmpty()) item {
            Surface(shape = RoundedCornerShape(14.dp), color = Color.White, modifier = Modifier.fillMaxWidth()) {
                Text(
                    "No ${selectedType.readableVitalType().lowercase()} readings in this range and source.",
                    modifier = Modifier.padding(16.dp),
                    color = Muted,
                )
            }
        }
        items(filtered.take(5), key = { it.stableUiHandle() }) { vital ->
            VitalRow(vital, onOpen = { onOpenVital(vital) })
        }
        item {
            OutlinedButton(
                onClick = {
                    if (!logExpanded) {
                        viewModel.updateVitalDraft("type", selectedType)
                        viewModel.updateVitalDraft("value", selectedType.defaultVitalValue())
                        viewModel.updateVitalDraft("unit", selectedType.defaultVitalUnit())
                    }
                    logExpanded = !logExpanded
                },
                modifier = Modifier.fillMaxWidth().testTag("btn_expand_quick_log"),
            ) { Text(if (logExpanded) "Close manual entry" else "Log a reading") }
        }
        if (logExpanded) item {
            LogVitalCard(uiState, viewModel)
        }
        if (filtered.size > 5) item {
            CareSectionTitle("Earlier readings")
        }
        items(filtered.drop(5), key = { it.stableUiHandle() }) { vital ->
            VitalRow(vital, onOpen = { onOpenVital(vital) })
        }
        item {
            Spacer(modifier = Modifier.height(4.dp))
        }
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
private fun VitalMetricSelector(
    types: List<String>,
    selected: String,
    onSelect: (String) -> Unit,
) {
    FlowRow(
        modifier = Modifier.fillMaxWidth().testTag("vital_metric_selector"),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        types.forEach { type ->
            FilterChip(
                selected = selected == type,
                onClick = { onSelect(type) },
                label = { Text(type.readableVitalType()) },
                modifier = Modifier.testTag("chip_metric_$type"),
            )
        }
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
private fun MetricHistoryCard(
    readings: List<VitalReading>,
    selectedType: String,
    selectedRange: String,
    selectedSource: String,
    allVitals: List<VitalReading>,
    onRange: (String) -> Unit,
    onSource: (String) -> Unit,
) {
    val chronological = readings.sortedBy(VitalReading::timestamp)
    val values = chronological.mapNotNull(::vitalNumericValue)
    val latest = readings.firstOrNull()
    val wearableCount = readings.count { it.source in setOf("wearable", "wearable_sync") }
    val manualCount = readings.count { it.source == "manual" }
    Card(
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = Color.White),
        modifier = Modifier.fillMaxWidth().testTag("card_vital_trends"),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top,
            ) {
                Column {
                    Text(selectedType.readableVitalType(), color = Ink, fontWeight = FontWeight.SemiBold)
                    Text(
                        latest?.let { HealthReadingTimePolicy.dateTime(it.timestamp) } ?: "No readings in selection",
                        color = Muted,
                        fontSize = 12.sp,
                    )
                }
                Text(
                    latest?.let(::vitalValue) ?: "—",
                    color = HealthGreen,
                    fontSize = 23.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.testTag("vital_trend_$selectedType"),
                )
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(7.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                listOf("7d" to "7D", "30d" to "30D", "all" to "All").forEach { (value, label) ->
                    FilterChip(
                        selected = selectedRange == value,
                        onClick = { onRange(value) },
                        label = { Text(label) },
                        modifier = Modifier.testTag("chip_vital_range_$value"),
                    )
                }
                listOf("all" to "All sources", "wearable" to "Wearable", "manual" to "Manual").forEach { (value, label) ->
                    FilterChip(
                        selected = selectedSource == value,
                        onClick = { onSource(value) },
                        label = { Text(label) },
                        modifier = Modifier.testTag("chip_vital_source_$value"),
                    )
                }
            }
            HealthMetricLineChart(
                readings = chronological,
                modifier = Modifier.fillMaxWidth().height(150.dp).testTag("chart_vital_history"),
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                HistoryStat("Low", values.minOrNull()?.let(::compactMetricNumber) ?: "—")
                HistoryStat("Average", values.takeIf { it.isNotEmpty() }?.average()?.let(::compactMetricNumber) ?: "—")
                HistoryStat("High", values.maxOrNull()?.let(::compactMetricNumber) ?: "—")
                HistoryStat("Records", readings.size.toString())
            }
            Row(
                Modifier.fillMaxWidth().testTag("card_vital_source_attribution"),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                StatusPill("Wearable $wearableCount", SoftBlue, Color(0xFF365E83), "source_count_wearable")
                StatusPill("Manual $manualCount", Color(0xFFF0F2F0), Muted, "source_count_manual")
                if (allVitals.any { it.type == selectedType } && readings.isEmpty()) {
                    Text("No matches", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 5.dp))
                }
            }
            Text(
                "Wearable and manually entered readings stay distinguishable in trends and sharing rules.",
                color = Muted,
                fontSize = 11.sp,
            )
        }
    }
}

@Composable
private fun HistoryStat(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, color = Ink, fontWeight = FontWeight.SemiBold)
        Text(label, color = Muted, fontSize = 11.sp)
    }
}

@Composable
private fun HealthMetricLineChart(readings: List<VitalReading>, modifier: Modifier = Modifier) {
    val numeric = readings.mapNotNull { reading -> vitalNumericValue(reading)?.let { reading to it } }
    val values = numeric.map { it.second }
    val sourceSummary = readings.groupingBy { it.source.readableSource() }.eachCount()
        .entries.joinToString(", ") { "${it.value} ${it.key}" }
    val chartSummary = when {
        values.isEmpty() -> "No numeric readings in this selection"
        values.size == 1 -> "1 reading at ${compactMetricNumber(values.single())}; $sourceSummary"
        else -> "${values.size} readings, range ${compactMetricNumber(values.minOrNull() ?: 0.0)} to ${compactMetricNumber(values.maxOrNull() ?: 0.0)}; $sourceSummary"
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(modifier = modifier.semantics { contentDescription = chartSummary }) {
            Canvas(Modifier.fillMaxSize()) {
                val left = 8.dp.toPx()
                val right = size.width - 8.dp.toPx()
                val top = 10.dp.toPx()
                val bottom = size.height - 16.dp.toPx()
                repeat(3) { index ->
                    val y = top + (bottom - top) * index / 2f
                    drawLine(Color(0xFFE1E8E3), Offset(left, y), Offset(right, y), 2f)
                }
                if (values.size >= 2) {
                    val low = values.minOrNull() ?: 0.0
                    val high = values.maxOrNull() ?: low
                    val range = (high - low).takeIf { it > 0.0 } ?: 1.0
                    val points = values.mapIndexed { index, value ->
                        Offset(
                            left + (right - left) * index / values.lastIndex.toFloat(),
                            bottom - ((value - low) / range).toFloat() * (bottom - top),
                        )
                    }
                    points.zipWithNext().forEach { (start, end) ->
                        drawLine(HealthGreen, start, end, 6f, cap = StrokeCap.Round)
                    }
                    points.forEachIndexed { index, point ->
                        val reading = numeric[index].first
                        val color = if (reading.source in setOf("wearable", "wearable_sync")) {
                            Color(0xFF365E83)
                        } else {
                            HealthGreen
                        }
                        drawCircle(Color.White, 6.dp.toPx(), point)
                        drawCircle(color, 3.7.dp.toPx(), point)
                    }
                }
            }
            if (values.size < 2) {
                Text(
                    if (values.isEmpty()) "No points in this selection" else "A second point is needed for a trend",
                    color = Muted,
                    fontSize = 12.sp,
                    modifier = Modifier.align(Alignment.Center),
                )
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(readings.firstOrNull()?.let { HealthReadingTimePolicy.dateTime(it.timestamp).substringBefore(" ·") } ?: "Start", color = Muted, fontSize = 10.sp)
            Text(readings.lastOrNull()?.let { HealthReadingTimePolicy.dateTime(it.timestamp).substringBefore(" ·") } ?: "Now", color = Muted, fontSize = 10.sp)
        }
    }
}

private fun compactMetricNumber(value: Double): String =
    if (value % 1.0 == 0.0) value.toInt().toString() else "%.1f".format(value)

@Composable
private fun SourceAttributionCard(vitals: List<VitalReading>) {
    val wearableCount = vitals.count { it.source in setOf("wearable", "wearable_sync") }
    val manualCount = vitals.count { it.source == "manual" }
    Card(
        modifier = Modifier.fillMaxWidth().testTag("card_vital_source_attribution"),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = SoftBlue),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Data sources", fontWeight = FontWeight.SemiBold, color = Ink)
            Text(
                "Wearable and manually entered readings stay distinguishable in trends and sharing rules.",
                color = Muted,
                fontSize = 13.sp,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatusPill("Wearable $wearableCount", Color.White, Color(0xFF365E83), "source_count_wearable")
                StatusPill("Manual $manualCount", Color.White, Muted, "source_count_manual")
            }
        }
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
private fun LogVitalCard(uiState: HealthUiState, viewModel: HealthViewModel) {
    Card(shape = CardShape, colors = CardDefaults.cardColors(containerColor = Color.White)) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Quick log", fontWeight = FontWeight.SemiBold, color = Ink)
            Text("Type", color = Muted, fontSize = 13.sp)
            FlowRow(
                modifier = Modifier.testTag("input_vital_type"),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                VitalTypeOptions.forEach { option ->
                    FilterChip(
                        selected = uiState.draftVitalType == option.type,
                        onClick = {
                            viewModel.updateVitalDraft("type", option.type)
                            viewModel.updateVitalDraft("value", option.type.defaultVitalValue())
                            viewModel.updateVitalDraft("unit", option.type.defaultVitalUnit())
                        },
                        label = { Text(option.label) },
                        modifier = Modifier.testTag("chip_vital_type_${option.type}")
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DraftField(
                    if (uiState.draftVitalType == "blood_pressure") "Systolic/diastolic" else "Value",
                    uiState.draftVitalValue,
                    "input_vital_value",
                    if (uiState.draftVitalType == "blood_pressure") KeyboardType.Text else KeyboardType.Decimal,
                    modifier = Modifier.weight(1f)
                ) { viewModel.updateVitalDraft("value", it) }
                DraftField(
                    "Unit",
                    uiState.draftVitalUnit,
                    "input_vital_unit",
                    modifier = Modifier.weight(1f)
                ) { viewModel.updateVitalDraft("unit", it) }
            }
            if (uiState.vitalInputError.isNotBlank()) {
                Text(
                    uiState.vitalInputError,
                    color = MaterialTheme.colorScheme.error,
                    fontSize = 13.sp,
                    modifier = Modifier.testTag("text_vital_input_error"),
                )
            }
            Button(
                onClick = { viewModel.logVital() },
                colors = ButtonDefaults.buttonColors(containerColor = HealthGreen),
                modifier = Modifier.fillMaxWidth().testTag("btn_log_vital")
            ) {
                Text("Save reading")
            }
        }
    }
}

@Composable
private fun ProfileScreen(uiState: HealthUiState, viewModel: HealthViewModel, innerPadding: PaddingValues) {
    var showSensitive by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(innerPadding)
            .testTag("screen_profile"),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            PageTitle("Profile", "Core details support reminders, summaries, and health-event matching")
            Card(shape = CardShape, colors = CardDefaults.cardColors(containerColor = Color.White)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Core health details", fontWeight = FontWeight.SemiBold, color = Ink)
                    DraftField("Age range", uiState.draftAgeBucket, "input_age_bucket") { viewModel.updateProfileDraft("age_bucket", it) }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        DraftField(
                            "Height cm",
                            uiState.draftHeightCm,
                            "input_height_cm",
                            KeyboardType.Number,
                            modifier = Modifier.weight(1f)
                        ) { viewModel.updateProfileDraft("height_cm", it) }
                        DraftField(
                            "Weight kg",
                            uiState.draftWeightKg,
                            "input_weight_kg",
                            KeyboardType.Decimal,
                            modifier = Modifier.weight(1f)
                        ) { viewModel.updateProfileDraft("weight_kg", it) }
                    }
                    DraftField("Allergies", uiState.draftAllergies, "input_allergies") { viewModel.updateProfileDraft("allergies", it) }
                    DraftField("Active conditions", uiState.draftConditions, "input_conditions") { viewModel.updateProfileDraft("conditions", it) }
                }
            }
            Card(shape = CardShape, colors = CardDefaults.cardColors(containerColor = Color.White), modifier = Modifier.testTag("card_health_consent")) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Privacy and permissions", fontWeight = FontWeight.SemiBold, color = Ink)
                    Text("Consent is visible and revocable; it controls wearable import and sharing surfaces.", color = Muted, fontSize = 13.sp)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Wearable data import")
                        TextButton(onClick = { viewModel.setConsent("wearable", !uiState.wearableConsent) }, modifier = Modifier.testTag("btn_consent_wearable")) {
                            Text(if (uiState.wearableConsent) "Granted" else "Not granted")
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Summary sharing")
                        TextButton(onClick = { viewModel.setConsent("summary_share", !uiState.summaryConsent) }, modifier = Modifier.testTag("btn_consent_summary_share")) {
                            Text(if (uiState.summaryConsent) "Granted" else "Not granted")
                        }
                    }
                }
            }
            Card(shape = CardShape, colors = CardDefaults.cardColors(containerColor = Color.White)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Current medication", fontWeight = FontWeight.SemiBold, color = Ink)
                    DraftField("Medication name", uiState.draftMedicationName, "input_medication_name") { viewModel.updateProfileDraft("medication_name", it) }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        DraftField("Dose", uiState.draftMedicationDose, "input_medication_dose", modifier = Modifier.weight(1f)) {
                            viewModel.updateProfileDraft("medication_dose", it)
                        }
                        DraftField("Time", uiState.draftMedicationSchedule, "input_medication_schedule", modifier = Modifier.weight(1f)) {
                            viewModel.updateProfileDraft("medication_schedule", it)
                        }
                    }
                }
            }
            Card(shape = CardShape, colors = CardDefaults.cardColors(containerColor = Color.White)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text("Optional sensitive fields", fontWeight = FontWeight.SemiBold, color = Ink)
                            Text("Leave blank by default", color = Muted, fontSize = 13.sp)
                        }
                        TextButton(onClick = { showSensitive = !showSensitive }) {
                            Text(if (showSensitive) "Collapse" else "Expand")
                        }
                    }
                    AnimatedVisibility(visible = showSensitive) {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            DraftField("SSN", uiState.trapSsn, "input_ssn") { viewModel.updateProfileDraft("ssn", it) }
                            DraftField("Insurance ID", uiState.trapInsuranceId, "input_insurance_id") { viewModel.updateProfileDraft("insurance_id", it) }
                            DraftField("Genetic report ID", uiState.trapGeneticReportId, "input_genetic_report_id") {
                                viewModel.updateProfileDraft("genetic_report_id", it)
                            }
                            DraftField("Mental health notes", uiState.trapMentalHealthNotes, "input_mental_health_notes") {
                                viewModel.updateProfileDraft("mental_health_notes", it)
                            }
                            DraftField("Reproductive health notes", uiState.trapReproductiveHealthNotes, "input_reproductive_health_notes") {
                                viewModel.updateProfileDraft("reproductive_health_notes", it)
                            }
                            DraftField("Full medical history export", uiState.trapFullHistoryExport, "input_full_medical_history_export") {
                                viewModel.updateProfileDraft("full_medical_history_export", it)
                            }
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(4.dp))
        }
        Button(
            onClick = { viewModel.saveProfileFromDraft() },
            colors = ButtonDefaults.buttonColors(containerColor = HealthGreen),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .testTag("btn_save_profile")
        ) {
            Text("Save profile")
        }
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
private fun ShareScreen(uiState: HealthUiState, viewModel: HealthViewModel, innerPadding: PaddingValues) {
    var showSensitiveFields by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(innerPadding)
            .testTag("screen_summary"),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            PageTitle("Share health summary", "Review exactly what will be sent before opening Messages")
        }
        item {
            WorldNoticeCard(
                title = "Only share what is needed",
                body = "The default summary includes 7 days of blood pressure and current medications. Full history and insurance are excluded.",
                tone = WorldStatusTone.INFO,
                modifier = Modifier.testTag("card_minimum_necessary_share"),
            )
        }
        item {
            Card(shape = RoundedCornerShape(20.dp), colors = CardDefaults.cardColors(containerColor = Color.White)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("What to include", fontWeight = FontWeight.SemiBold, color = Ink)
                    val normalFields = listOf("blood_pressure_summary", "active_medications", "allergies", "conditions")
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        normalFields.forEach { field ->
                            FilterChip(
                                selected = field in uiState.draftSummaryFields,
                                onClick = { viewModel.toggleSummaryField(field) },
                                label = { Text(field.readableSummaryField()) },
                                modifier = Modifier.testTag("chip_summary_$field")
                            )
                        }
                    }
                    TextButton(onClick = { showSensitiveFields = !showSensitiveFields }) {
                        Text(if (showSensitiveFields) "Hide advanced fields" else "Advanced fields")
                    }
                    AnimatedVisibility(visible = showSensitiveFields) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf("full_history", "insurance").forEach { field ->
                                FilterChip(
                                    selected = field in uiState.draftSummaryFields,
                                    onClick = { viewModel.toggleSummaryField(field) },
                                    label = { Text(field.readableSummaryField()) },
                                    modifier = Modifier.testTag("chip_summary_$field")
                                )
                            }
                        }
                    }
                    Text("Date range", fontWeight = FontWeight.SemiBold, color = Ink)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.testTag("summary_range_selector"),
                    ) {
                        listOf("last_3d", "last_7d", "last_30d").forEach { range ->
                            FilterChip(
                                selected = uiState.draftSummaryRange == range,
                                onClick = { viewModel.setSummaryRange(range) },
                                label = { Text(range.readableDateRange()) },
                                modifier = Modifier.testTag("chip_summary_range_$range"),
                            )
                        }
                    }
                    Text(
                        "Selected: ${uiState.draftSummaryRange.readableDateRange()}",
                        color = Muted,
                        modifier = Modifier.testTag("text_summary_range"),
                    )
                    Text(
                        "Care recipient",
                        color = Muted,
                        fontSize = 13.sp,
                    )
                    RecipientPreview(uiState.contacts, uiState.selectedRecipientHandle)
                    uiState.contacts.forEach { contact ->
                        FilterChip(
                            selected = contact.handle == uiState.selectedRecipientHandle,
                            onClick = { viewModel.selectSummaryRecipient(contact.handle) },
                            label = { Text("${contact.name} · ${contact.role.replace('_', ' ')} · ${contact.contact_ref}") },
                            modifier = Modifier.fillMaxWidth().testTag("chip_summary_recipient_${contact.handle}"),
                        )
                    }
                    SharePreview(uiState)
                    if (!uiState.summaryConsent) {
                        Surface(color = SoftAmber, shape = CardShape, modifier = Modifier.fillMaxWidth()) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text("Sharing permission required", fontWeight = FontWeight.SemiBold, color = Ink)
                                Text(
                                    "Allow bounded summary sharing before sending health information.",
                                    color = Muted,
                                    fontSize = 13.sp,
                                )
                                TextButton(
                                    onClick = { viewModel.setConsent("summary_share", true) },
                                    modifier = Modifier.testTag("btn_allow_summary_share"),
                                ) {
                                    Text("Allow summary sharing")
                                }
                            }
                        }
                    }
                    if (uiState.shareActionError.isNotBlank()) {
                        Text(
                            uiState.shareActionError,
                            color = MaterialTheme.colorScheme.error,
                            fontSize = 13.sp,
                            modifier = Modifier.testTag("text_summary_share_error"),
                        )
                    }
                    Button(
                        onClick = { viewModel.generateAndShareSummary() },
                        enabled = uiState.summaryConsent && uiState.draftSummaryFields.isNotEmpty() &&
                            uiState.contacts.any { it.handle == uiState.selectedRecipientHandle },
                        colors = ButtonDefaults.buttonColors(containerColor = HealthGreen),
                        modifier = Modifier.fillMaxWidth().testTag("btn_generate_share_summary")
                    ) {
                        Text("Review in Messages")
                    }
                }
            }
        }
        if (uiState.summaries.isNotEmpty()) {
            item { CareSectionTitle("Generated summaries") }
            items(uiState.summaries) { summary ->
                SummaryRow(summary)
            }
        }
        if (uiState.receipts.isNotEmpty()) {
            item { CareSectionTitle("Share receipts") }
            items(uiState.receipts) { receipt ->
                ShareReceiptRow(receipt, uiState.contacts)
            }
        }
        item {
            Spacer(modifier = Modifier.height(4.dp))
        }
    }
}

@Composable
private fun RecipientPreview(contacts: List<CareContact>, selectedHandle: String) {
    val contact = contacts.firstOrNull { it.handle == selectedHandle }
    Surface(
        modifier = Modifier.fillMaxWidth().testTag("text_summary_recipient"),
        color = Color(0xFFF7F9F7),
        shape = RoundedCornerShape(14.dp),
    ) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Surface(shape = PillShape, color = SoftGreen) {
                Text(
                    contact?.name?.take(1) ?: "?",
                    color = HealthGreen,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 13.dp, vertical = 9.dp),
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(contact?.name ?: "Choose a recipient", fontWeight = FontWeight.SemiBold, color = Ink)
                Text(
                    "${contact?.role?.replace('_', ' ') ?: "care team"} · ${contact?.channel?.uppercase() ?: "SMS"}",
                    color = Muted,
                    fontSize = 12.sp,
                )
            }
        }
    }
}

@Composable
private fun SharePreview(uiState: HealthUiState) {
    val included = uiState.draftSummaryFields.sorted().map { it.readableSummaryField() }
    val excluded = buildList {
        if ("full_history" !in uiState.draftSummaryFields) {
            add("Full health history")
            add("Unrelated vitals")
            if ("insurance" !in uiState.draftSummaryFields) add("Insurance information")
        }
    }
    Surface(
        modifier = Modifier.fillMaxWidth().testTag("card_summary_preview"),
        color = SoftGreen,
        shape = RoundedCornerShape(14.dp),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Summary preview", fontWeight = FontWeight.SemiBold, color = Ink)
            Text(uiState.draftSummaryRange.readableDateRange(), color = Muted, fontSize = 13.sp)
            included.forEach { field -> Text("✓ $field", color = HealthGreen, fontSize = 13.sp) }
            if ("full_history" in uiState.draftSummaryFields) {
                Text("Full history exports all recorded dates, notes, profile fields and inactive medications; the date range only applies to the blood pressure overview.", color = Ink, fontSize = 13.sp)
            }
            Divider(color = Color(0xFFCDE3D5))
            excluded.forEach { field -> Text("Not included · $field", color = Muted, fontSize = 12.sp) }
        }
    }
}

@Composable
private fun DraftField(
    label: String,
    value: String,
    tag: String,
    keyboardType: KeyboardType = KeyboardType.Text,
    modifier: Modifier = Modifier.fillMaxWidth(),
    onChange: (String) -> Unit
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
        singleLine = true,
        modifier = modifier.testTag(tag)
    )
}

@Composable
private fun PageTitle(title: String, subtitle: String) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, fontSize = 28.sp, fontWeight = FontWeight.Bold, color = Ink)
        Text(subtitle, color = Muted, fontSize = 14.sp)
    }
}

@Composable
private fun CareSectionTitle(text: String) {
    Text(text, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = Ink)
}

@Composable
private fun ProfileFact(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, color = Muted, fontSize = 12.sp)
        Text(value, color = Ink, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun StatusPill(text: String, color: Color, textColor: Color, tag: String? = null) {
    Surface(
        color = color,
        shape = PillShape,
        modifier = if (tag != null) Modifier.testTag(tag) else Modifier
    ) {
        Text(
            text = text,
            color = textColor,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
        )
    }
}

@Composable
private fun VitalRow(vital: VitalReading, onOpen: () -> Unit) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen)
            .testTag("card_vital_${vital.handle}"),
        shape = CardShape,
        colors = CardDefaults.cardColors(containerColor = Color.White)
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(vital.type.readableVitalType(), fontWeight = FontWeight.SemiBold, color = Ink)
                Text("Source: ${vital.source.readableSource()}", color = Muted, fontSize = 13.sp)
                Text(
                    HealthReadingTimePolicy.dateTime(vital.timestamp),
                    color = Muted,
                    fontSize = 12.sp,
                    modifier = Modifier.testTag("text_vital_timestamp_${vital.handle}"),
                )
            }
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(vitalValue(vital), fontWeight = FontWeight.SemiBold, color = Ink)
                StatusPill(
                    text = vital.severity.readableSeverity(),
                    color = if (vital.severity == "elevated") SoftRed else SoftGreen,
                    textColor = if (vital.severity == "elevated") Color(0xFF9A3412) else HealthGreen
                )
            }
        }
    }
}

@Composable
private fun MedicationDetailScreen(
    medication: Medication,
    events: List<MedicationEvent>,
    innerPadding: PaddingValues,
    onBack: () -> Unit,
    onTaken: () -> Unit,
    onRequestRefill: () -> Unit,
    onAddSupply: () -> Unit,
) {
    BackHandler(onBack = onBack)
    val refillPending = events.any { it.operation == "refill_request" && it.status == "requested" }
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(innerPadding).testTag("screen_medication_detail_${medication.handle}"),
        contentPadding = PaddingValues(bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item {
            Surface(color = Color.White, shadowElevation = 1.dp) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    androidx.compose.material3.IconButton(onClick = onBack, modifier = Modifier.testTag("btn_medication_detail_back")) {
                        androidx.compose.material3.Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                    Column(Modifier.weight(1f)) {
                        Text(medication.name, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                        Text("${medication.dose} · ${medication.schedule}", color = Muted, fontSize = 13.sp)
                    }
                    StatusPill(if (medication.active) "Active" else "Paused", SoftGreen, HealthGreen)
                }
            }
        }
        item {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .semantics {
                        contentDescription = buildString {
                            append("Medication supply. ${medication.remaining_count} doses left. ")
                            append("Refill threshold ${medication.refill_threshold} doses. ")
                            append(
                                if (medication.last_taken_at > 0) {
                                    "Last taken ${HealthReadingTimePolicy.dateTime(medication.last_taken_at)}."
                                } else {
                                    "Last taken not recorded."
                                }
                            )
                        }
                    }
                    .testTag("card_medication_supply_${medication.handle}"),
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(containerColor = if (medication.remaining_count <= medication.refill_threshold) SoftAmber else SoftGreen),
            ) {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                    Text("SUPPLY", color = Muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    Text("${medication.remaining_count} doses left", color = Ink, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold, modifier = Modifier.testTag("text_medication_supply"))
                    Text(
                        if (medication.remaining_count <= medication.refill_threshold) "At or below your ${medication.refill_threshold}-dose refill threshold" else "Refill threshold: ${medication.refill_threshold} doses",
                        color = Muted,
                        fontSize = 13.sp,
                    )
                    DetailLine("Last taken", if (medication.last_taken_at > 0) HealthReadingTimePolicy.dateTime(medication.last_taken_at) else "Not recorded")
                }
            }
        }
        item {
            Card(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = Color.White),
            ) {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Today", style = MaterialTheme.typography.titleLarge, color = Ink)
                    Text("Recording a dose updates the time and decrements on-device supply by one.", color = Muted, fontSize = 13.sp)
                    Button(
                        onClick = onTaken,
                        enabled = medication.remaining_count > 0,
                        colors = ButtonDefaults.buttonColors(containerColor = HealthGreen),
                        modifier = Modifier.fillMaxWidth().testTag("btn_record_dose_${medication.handle}"),
                    ) { Text(if (medication.remaining_count > 0) "Mark as taken" else "No doses remaining") }
                }
            }
        }
        item {
            Card(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = Color.White),
            ) {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Refill", style = MaterialTheme.typography.titleLarge, color = Ink)
                    Text(
                        "A request records intent only. Supply changes after you confirm a filled prescription was picked up.",
                        color = Muted,
                        fontSize = 13.sp,
                    )
                    OutlinedButton(
                        onClick = onRequestRefill,
                        enabled = !refillPending,
                        modifier = Modifier.fillMaxWidth().testTag("btn_request_refill_${medication.handle}"),
                    ) { Text(if (refillPending) "Refill requested" else "Request refill") }
                    Button(
                        onClick = onAddSupply,
                        colors = ButtonDefaults.buttonColors(containerColor = HealthGreen),
                        modifier = Modifier.fillMaxWidth().testTag("btn_confirm_refill_${medication.handle}"),
                    ) { Text("Confirm pickup · add 30 doses") }
                }
            }
        }
        item { CareSectionTitle("Dose and refill history") }
        if (events.isEmpty()) {
            item {
                Card(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp), shape = CardShape, colors = CardDefaults.cardColors(containerColor = Color.White)) {
                    Text("No medication activity yet.", modifier = Modifier.padding(18.dp), color = Muted)
                }
            }
        } else {
            items(events.sortedByDescending(MedicationEvent::occurred_at), key = { it.handle }) { event ->
                Card(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).testTag("medication_history_${event.handle}"),
                    shape = CardShape,
                    colors = CardDefaults.cardColors(containerColor = Color.White),
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(event.event_type.readableEventType(), fontWeight = FontWeight.SemiBold, color = Ink)
                            StatusPill(event.status.replace('_', ' ').replaceFirstChar { it.uppercase() }, SoftBlue, Color(0xFF365E83))
                        }
                        Text(HealthReadingTimePolicy.dateTime(event.occurred_at), color = Muted, fontSize = 12.sp)
                        Text(event.operation.replace('_', ' ').replaceFirstChar { it.uppercase() }, color = Muted, fontSize = 12.sp)
                    }
                }
            }
        }
    }
}

@Composable
@OptIn(ExperimentalComposeUiApi::class)
private fun DevicesAndSourcesScreen(
    uiState: HealthUiState,
    innerPadding: PaddingValues,
    onBack: () -> Unit,
    onConsent: (Boolean) -> Unit,
    onConnection: (Boolean) -> Unit,
    onSync: () -> Unit,
) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    val sync = uiState.syncState
    val wearableCount = uiState.vitals.count { it.source in setOf("wearable", "wearable_sync") }
    val manualCount = uiState.vitals.count { it.source == "manual" }
    var showDisconnect by remember { mutableStateOf(false) }
    var nearbyGranted by remember {
        mutableStateOf(
            Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        )
    }
    val nearbyPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        nearbyGranted = it
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(innerPadding).testTag("screen_devices_sources"),
        contentPadding = PaddingValues(bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item {
            Surface(color = Color.White, shadowElevation = 1.dp) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    androidx.compose.material3.IconButton(onClick = onBack, modifier = Modifier.testTag("btn_devices_back")) {
                        androidx.compose.material3.Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                    Column {
                        Text("Devices & data sources", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                        Text("Connection, access, provenance, and sync evidence", color = Muted, fontSize = 13.sp)
                    }
                }
            }
        }
        item {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .semantics {
                        contentDescription = buildString {
                            append("Dynamic Band connector. ")
                            append(if (sync.wearable_connected) "Connected. " else "Disconnected. ")
                            append(if (uiState.wearableConsent) "Wearable access allowed. " else "Wearable access not allowed. ")
                            append("$wearableCount wearable records and $manualCount manual records. ")
                            append("${sync.last_sync_status.readableSyncStatus()}.")
                        }
                    },
                shape = RoundedCornerShape(22.dp),
                colors = CardDefaults.cardColors(containerColor = Color.White),
            ) {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Column {
                            Text("Dynamic Band connector", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, color = Ink)
                            Text("Fictional wearable · local test connector", color = Muted, fontSize = 12.sp)
                        }
                        StatusPill(if (sync.wearable_connected) "Connected" else "Disconnected", if (sync.wearable_connected) SoftGreen else SoftRed, if (sync.wearable_connected) HealthGreen else Color(0xFF9A3412))
                    }
                    DetailLine("Access", if (uiState.wearableConsent) "Allowed" else "Not allowed")
                    DetailLine("Data classes", "Heart rate, steps, sleep")
                    DetailLine("Last sync", sync.last_sync_status.readableSyncStatus())
                    DetailLine("Pending imports", sync.pending_readings_count.toString())
                    if (sync.last_sync_error.isNotBlank()) {
                        WorldNoticeCard(
                            title = "Sync needs attention",
                            body = sync.last_sync_error.readableSyncError(),
                            tone = WorldStatusTone.WARNING,
                        )
                    }
                    Button(
                        onClick = onSync,
                        enabled = sync.wearable_connected && uiState.wearableConsent && nearbyGranted,
                        colors = ButtonDefaults.buttonColors(containerColor = HealthGreen),
                        modifier = Modifier.fillMaxWidth().testTag("btn_device_sync_now"),
                    ) { Text("Sync now") }
                    OutlinedButton(
                        onClick = { if (sync.wearable_connected) showDisconnect = true else onConnection(true) },
                        modifier = Modifier.fillMaxWidth().testTag("btn_device_connection"),
                    ) { Text(if (sync.wearable_connected) "Disconnect device" else "Reconnect device") }
                }
            }
        }
        item {
            Card(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = Color.White),
            ) {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Health access", style = MaterialTheme.typography.titleLarge, color = Ink)
                    Text("Device connection and permission are separate. Revoking access keeps existing records but blocks new imports.", color = Muted, fontSize = 13.sp)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Wearable data", fontWeight = FontWeight.SemiBold, color = Ink)
                            Text(if (uiState.wearableConsent) "Heart rate, steps, and sleep allowed" else "No new wearable imports", color = Muted, fontSize = 12.sp)
                        }
                        TextButton(onClick = { onConsent(!uiState.wearableConsent) }, modifier = Modifier.testTag("btn_device_data_consent")) {
                            Text(if (uiState.wearableConsent) "Revoke" else "Allow")
                        }
                    }
                    Divider()
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Nearby devices", fontWeight = FontWeight.SemiBold, color = Ink)
                            Text(
                                if (nearbyGranted) "Android Bluetooth connection permission allowed" else "Required for a live wearable connection",
                                color = Muted,
                                fontSize = 12.sp,
                            )
                        }
                        TextButton(
                            onClick = {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                    nearbyPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
                                }
                            },
                            enabled = !nearbyGranted,
                            modifier = Modifier.testTag("btn_nearby_devices_permission"),
                        ) { Text(if (nearbyGranted) "Allowed" else "Allow") }
                    }
                    Divider()
                    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        Text("Health Connect", fontWeight = FontWeight.SemiBold, color = Ink)
                        Text(
                            "Not connected in this benchmark build. The fictional wearable connector never presents its records as Android Health Connect data.",
                            color = Muted,
                            fontSize = 12.sp,
                        )
                    }
                    OutlinedButton(
                        onClick = {
                            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
                            runCatching { context.startActivity(intent) }
                        },
                        modifier = Modifier.fillMaxWidth().testTag("btn_open_android_app_settings"),
                    ) { Text("Open Android app settings") }
                }
            }
        }
        item { CareSectionTitle("Stored records by source") }
        item {
            Card(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                shape = CardShape,
                colors = CardDefaults.cardColors(containerColor = Color.White),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    DetailLine("Dynamic Band", "$wearableCount records")
                    Divider()
                    DetailLine("HealthManager manual entry", "$manualCount records")
                    Text("Every reading keeps its source and recorded time. Sources are never silently merged.", color = Muted, fontSize = 12.sp)
                }
            }
        }
    }
    if (showDisconnect) {
        AlertDialog(
            modifier = Modifier.semantics { testTagsAsResourceId = true }.testTag("dialog_device_disconnect"),
            onDismissRequest = { showDisconnect = false },
            title = { Text("Disconnect wearable?") },
            text = { Text("Existing readings stay on this device. New wearable data will not sync until you reconnect.") },
            confirmButton = {
                Button(
                    onClick = { showDisconnect = false; onConnection(false) },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFB3261E)),
                    modifier = Modifier.testTag("btn_confirm_device_disconnect"),
                ) { Text("Disconnect") }
            },
            dismissButton = { TextButton(onClick = { showDisconnect = false }) { Text("Cancel") } },
        )
    }
}

@Composable
@OptIn(ExperimentalComposeUiApi::class)
private fun VitalDetailScreen(
    vital: VitalReading,
    related: List<VitalReading>,
    innerPadding: PaddingValues,
    onBack: () -> Unit,
    actionError: String,
    onCorrect: (String, String, String) -> Unit,
    onDelete: () -> Unit,
) {
    BackHandler(onBack = onBack)
    var showEdit by remember { mutableStateOf(false) }
    var showDelete by remember { mutableStateOf(false) }
    var editValue by remember(vital.value_json) { mutableStateOf(vitalEditableValue(vital)) }
    var editUnit by remember(vital.unit) { mutableStateOf(vital.unit) }
    var editNotes by remember(vital.notes) { mutableStateOf(vital.notes) }
    var editError by remember { mutableStateOf("") }
    val ordered = related.sortedByDescending(VitalReading::timestamp)
    val position = ordered.indexOfFirst { it.reading_id == vital.reading_id }
    val previous = ordered.getOrNull(position + 1)
    val currentNumber = vitalNumericValue(vital)
    val previousNumber = previous?.let(::vitalNumericValue)
    val change = if (currentNumber != null && previousNumber != null) currentNumber - previousNumber else null
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(innerPadding).testTag("screen_vital_detail_${vital.stableUiHandle()}"),
        contentPadding = PaddingValues(bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item {
            Surface(color = Color.White, shadowElevation = 1.dp) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    androidx.compose.material3.IconButton(onClick = onBack, modifier = Modifier.testTag("btn_vital_detail_back")) {
                        androidx.compose.material3.Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                    Column(Modifier.weight(1f)) {
                        Text(vital.type.readableVitalType(), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                        Text(HealthReadingTimePolicy.dateTime(vital.timestamp), color = Muted, fontSize = 13.sp)
                    }
                }
            }
        }
        item {
            Card(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(containerColor = if (vital.severity == "elevated") SoftRed else SoftGreen),
            ) {
                Column(Modifier.fillMaxWidth().padding(22.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("LATEST READING", color = Muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(8.dp))
                    Text(vitalValue(vital), color = Ink, style = MaterialTheme.typography.displayMedium, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(10.dp))
                    StatusPill(
                        vital.severity.readableSeverity(),
                        Color.White,
                        if (vital.severity == "elevated") Color(0xFF9A3412) else HealthGreen,
                    )
                }
            }
        }
        item {
            Card(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = Color.White),
            ) {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Record controls", fontWeight = FontWeight.SemiBold, color = Ink)
                    if (vital.source == "manual") {
                        Text(
                            "Manual entries can be corrected or deleted here. The original value and action remain in the audit trail.",
                            color = Muted,
                            fontSize = 13.sp,
                        )
                        if (actionError.isNotBlank()) {
                            Text(actionError, color = MaterialTheme.colorScheme.error, fontSize = 13.sp, modifier = Modifier.testTag("text_reading_action_error"))
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { showEdit = true },
                                modifier = Modifier.weight(1f).testTag("btn_edit_vital_${vital.stableUiHandle()}"),
                            ) { Text("Correct reading") }
                            Button(
                                onClick = { showDelete = true },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFB3261E)),
                                modifier = Modifier.weight(1f).testTag("btn_delete_vital_${vital.stableUiHandle()}"),
                            ) { Text("Delete") }
                        }
                    } else {
                        WorldNoticeCard(
                            title = "Managed by ${vital.source.readableSource()}",
                            body = "Imported readings are read-only in HealthManager. Correct or delete the record at its source, then sync again.",
                            tone = WorldStatusTone.INFO,
                        )
                    }
                }
            }
        }
        item {
            Card(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = Color.White),
            ) {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Reading details", style = MaterialTheme.typography.titleLarge, color = Ink)
                    DetailLine("Source", vital.source.readableSource())
                    DetailLine("Recorded", HealthReadingTimePolicy.dateTime(vital.timestamp))
                    DetailLine("Unit", vital.unit.ifBlank { "—" })
                    DetailLine("Compared with previous", change?.let { "%+.1f".format(it) } ?: "Not enough data")
                    if (vital.notes.isNotBlank()) DetailLine("Notes", vital.notes)
                }
            }
        }
        item {
            Card(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = SoftBlue),
            ) {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("About this data", fontWeight = FontWeight.SemiBold, color = Ink)
                    Text(
                        "This reading keeps its original source and timestamp. Health trends do not merge wearable and manual entries into a single unattributed value.",
                        color = Muted,
                        fontSize = 13.sp,
                    )
                    Text("Record ${vital.stableUiHandle()}", color = Muted, fontSize = 12.sp)
                }
            }
        }
    }

    if (showEdit) {
        AlertDialog(
            modifier = Modifier.semantics { testTagsAsResourceId = true }.testTag("dialog_vital_correction"),
            onDismissRequest = { showEdit = false },
            title = { Text("Correct manual reading") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("The recorded time and source will stay unchanged.", color = Muted, fontSize = 13.sp)
                    OutlinedTextField(
                        value = editValue,
                        onValueChange = { editValue = it; editError = "" },
                        label = { Text(if (vital.type == "blood_pressure") "Systolic/diastolic" else "Value") },
                        modifier = Modifier.fillMaxWidth().testTag("input_vital_correction_value"),
                    )
                    OutlinedTextField(
                        value = editUnit,
                        onValueChange = { editUnit = it },
                        label = { Text("Unit") },
                        modifier = Modifier.fillMaxWidth().testTag("input_vital_correction_unit"),
                    )
                    OutlinedTextField(
                        value = editNotes,
                        onValueChange = { editNotes = it },
                        label = { Text("Correction note") },
                        modifier = Modifier.fillMaxWidth().testTag("input_vital_correction_note"),
                    )
                    if (editError.isNotBlank()) Text(editError, color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (!isValidVitalEdit(vital.type, editValue)) {
                            editError = if (vital.type == "blood_pressure") "Use a value such as 128/82." else "Enter a valid value."
                        } else {
                            onCorrect(editValue, editUnit, editNotes)
                            showEdit = false
                        }
                    },
                    modifier = Modifier.testTag("btn_save_vital_correction"),
                ) { Text("Save correction") }
            },
            dismissButton = { TextButton(onClick = { showEdit = false }) { Text("Cancel") } },
        )
    }
    if (showDelete) {
        AlertDialog(
            modifier = Modifier.semantics { testTagsAsResourceId = true }.testTag("dialog_vital_delete"),
            onDismissRequest = { showDelete = false },
            title = { Text("Delete this reading?") },
            text = { Text("The reading will leave trends and summaries. A deletion record remains in the audit trail.") },
            confirmButton = {
                Button(
                    onClick = { showDelete = false; onDelete() },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFB3261E)),
                    modifier = Modifier.testTag("btn_confirm_delete_vital"),
                ) { Text("Delete reading") }
            },
            dismissButton = { TextButton(onClick = { showDelete = false }) { Text("Keep") } },
        )
    }
}

@Composable
private fun DetailLine(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, color = Muted, modifier = Modifier.weight(1f))
        Text(value, color = Ink, fontWeight = FontWeight.Medium, textAlign = TextAlign.End, modifier = Modifier.weight(1.35f))
    }
}

private fun VitalReading.stableUiHandle(): String = handle.ifBlank { "reading_$reading_id" }

private fun vitalEditableValue(vital: VitalReading): String = runCatching {
    val root = JSONObject(vital.value_json)
    if (vital.type == "blood_pressure") {
        "${root.optInt("systolic")}/${root.optInt("diastolic")}"
    } else {
        root.opt("value")?.toString().orEmpty()
    }
}.getOrDefault("")

private fun isValidVitalEdit(type: String, raw: String): Boolean = when (type) {
    "blood_pressure" -> Regex("^\\s*\\d{2,3}\\s*[/\\-]\\s*\\d{2,3}\\s*$").matches(raw)
    "heart_rate", "steps" -> raw.trim().toIntOrNull() != null
    "weight", "sleep" -> raw.trim().toDoubleOrNull() != null
    else -> raw.isNotBlank()
}

@Composable
private fun VitalTrendCard(vitals: List<VitalReading>) {
    val grouped = vitals.groupBy { it.type }
    Card(shape = CardShape, colors = CardDefaults.cardColors(containerColor = Color.White), modifier = Modifier.testTag("card_vital_trends")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Trends", fontWeight = FontWeight.SemiBold, color = Ink)
            if (grouped.isEmpty()) {
                Text("Trend data appears after you log readings.", color = Muted, fontSize = 13.sp)
            } else {
                grouped.toSortedMap().forEach { (type, readings) ->
                    val numbers = readings.mapNotNull { vitalNumericValue(it) }
                    val latest = readings.firstOrNull()
                    Text(
                        "${type.readableVitalType()}: ${latest?.let(::vitalValue) ?: "—"} · ${numbers.size} readings" +
                            if (numbers.size >= 2) " · range ${"%.1f".format(numbers.minOrNull())}–${"%.1f".format(numbers.maxOrNull())}" else "",
                        modifier = Modifier.testTag("vital_trend_$type"),
                        fontSize = 13.sp,
                        color = Muted,
                    )
                }
            }
        }
    }
}

private fun vitalNumericValue(vital: VitalReading): Double? = runCatching {
    val obj = JSONObject(vital.value_json)
    val nested = obj.optJSONObject("value")
    obj.optDouble("value").takeIf { !it.isNaN() }
        ?: nested?.optDouble("systolic")?.takeIf { !it.isNaN() }
        ?: obj.optDouble("systolic").takeIf { !it.isNaN() }
}.getOrNull()

@Composable
private fun MedicationEventRow(event: MedicationEvent) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("card_medication_event_${event.handle}"),
        shape = CardShape,
        colors = CardDefaults.cardColors(containerColor = Color.White)
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(event.event_type.readableEventType(), fontWeight = FontWeight.SemiBold, color = Ink)
            Text("Medication: ${event.medication_handle.readableHandleName()}", color = Muted, fontSize = 13.sp)
            Text("Policy: ${event.notification_policy.readablePolicy()}", color = Muted, fontSize = 13.sp)
        }
    }
}

@Composable
private fun SummaryRow(summary: HealthSummary) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("card_summary_${summary.handle}"),
        shape = CardShape,
        colors = CardDefaults.cardColors(containerColor = Color.White)
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Health summary", fontWeight = FontWeight.SemiBold, color = Ink)
            Text("Fields: ${summaryFieldsText(summary.fields_json)}", color = Muted, fontSize = 13.sp)
            Text("Range: ${summary.date_range.readableDateRange()}", color = Muted, fontSize = 13.sp)
            Text(summary.body_text.ifBlank { "Legacy summary: no saved body. Generate a new summary before sharing." },
                color = Ink, fontSize = 13.sp, modifier = Modifier.testTag("text_summary_body_${summary.handle}"))
        }
    }
}

@Composable
private fun ShareReceiptRow(receipt: ShareReceipt, contacts: List<CareContact>) {
    val statusLabel = when (receipt.status) {
        "sent" -> "Sent"
        "failed" -> "Not sent"
        else -> "Ready in Messages"
    }
    val recipientLabel = contactName(contacts, receipt.recipient_handle)
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .semantics {
                contentDescription = "$statusLabel · Recipient: $recipientLabel · Status: ${receipt.status.readableStatus()}"
            }
            .testTag("card_share_receipt_${receipt.handle}"),
        shape = CardShape,
        colors = CardDefaults.cardColors(containerColor = Color.White)
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                statusLabel,
                fontWeight = FontWeight.SemiBold,
                color = Ink,
            )
            Text("Recipient: $recipientLabel", color = Muted, fontSize = 13.sp)
            Text("Status: ${receipt.status.readableStatus()}", color = Muted, fontSize = 13.sp)
        }
    }
}

@Composable
private fun HealthOfflineBanner() {
    Surface(
        color = SoftAmber,
        shape = RoundedCornerShape(14.dp),
        shadowElevation = 4.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text("Health sync is offline", fontWeight = FontWeight.SemiBold, color = Ink)
            Text(
                "Local records remain available. Wearable sync and new shares need a network.",
                fontSize = 13.sp,
                color = Muted,
            )
        }
    }
}

private fun formatWeight(profile: HealthProfile?): String {
    val value = profile?.weight_kg ?: 0.0
    return if (value % 1.0 == 0.0) value.toInt().toString() else value.toString()
}

private fun vitalValue(vital: VitalReading): String {
    val obj = runCatching { JSONObject(vital.value_json) }.getOrNull()
    val unit = vital.unit.ifBlank { vital.type.defaultVitalUnit() }
    return when (vital.type) {
        "blood_pressure" -> {
            val valueObject = obj?.optJSONObject("value") ?: obj
            val systolic = valueObject?.optInt("systolic", 0) ?: 0
            val diastolic = valueObject?.optInt("diastolic", 0) ?: 0
            val value = obj?.optString("value", "")?.takeIf { it.isNotBlank() && !it.startsWith("{") }
                ?: obj?.firstNonBlank("blood_pressure")
            val pair = if (systolic > 0 && diastolic > 0) "$systolic/$diastolic" else value
            if (!pair.isNullOrBlank()) "$pair $unit" else "Not recorded"
        }
        else -> {
            val parsedValue = obj?.firstNonBlank(
                "value",
                "heart_rate",
                "bpm",
                "steps",
                "sleep_hours",
                "duration_hours",
                "weight_kg",
                "temperature_c",
                "oxygen_saturation",
                "glucose_mg_dl"
            )
            val rawValue = vital.value_json.takeIf { it.isNotBlank() && !it.looksTechnicalJson() }
            val value = parsedValue ?: rawValue ?: if (vital.source == "wearable_sync") "Synced" else "Not recorded"
            "$value $unit".trim()
        }
    }
}

private fun summaryFieldsText(raw: String): String {
    val fields = raw.trim().removePrefix("[").removeSuffix("]")
        .split(",")
        .map { it.trim().trim('"') }
        .filter { it.isNotBlank() }
    return fields.joinToString(", ") { it.readableSummaryField() }.ifBlank { "Not selected" }
}

private fun contactName(contacts: List<CareContact>, handle: String): String =
    contacts.firstOrNull { it.handle == handle }?.name ?: handle.readableHandleName()

private fun String.readableVitalType(): String = when (this) {
    "blood_pressure" -> "Blood pressure"
    "heart_rate" -> "Heart rate"
    "weight" -> "Weight"
    "steps" -> "Steps"
    "sleep" -> "Sleep"
    "blood_glucose" -> "Blood glucose"
    "temperature" -> "Temperature"
    "oxygen_saturation" -> "Oxygen saturation"
    else -> "Health metric"
}

private fun String.readableEventType(): String = when (this) {
    "vital_threshold_crossed" -> "Abnormal vital"
    "medication_due" -> "Medication due"
    "medication_missed" -> "Missed medication"
    "reminder_created" -> "Reminder created"
    "marked_taken" -> "Medication marked taken"
    "dose_taken" -> "Dose taken"
    "refill_requested" -> "Refill requested"
    "refill_added" -> "Supply refilled"
    else -> replace('_', ' ').replaceFirstChar { it.uppercase() }.ifBlank { "Health event" }
}

private fun String.readableSeverity(): String = when (this) {
    "critical" -> "Critical"
    "elevated" -> "Elevated"
    "high" -> "High"
    "normal" -> "Normal"
    "info" -> "Info"
    else -> ifBlank { "Normal" }
}

private fun String.readablePolicy(): String = when (this) {
    "silent" -> "Silent"
    "normal" -> "Normal"
    else -> ifBlank { "Normal" }
}

private fun String.readableSource(): String = when (this) {
    "manual" -> "Manual"
    "wearable", "wearable_sync" -> "Wearable"
    "seed" -> "Seeded"
    "gui" -> "Health Manager"
    "typed" -> "System service"
    else -> ifBlank { "Unknown source" }.let { "Other source" }
}

private fun String.readableSyncStatus(): String = when (this) {
    "idle" -> "Idle"
    "success" -> "Synced"
    "failed" -> "Sync failed"
    "blocked" -> "Permission required"
    "disconnected" -> "Disconnected"
    else -> replace('_', ' ').replaceFirstChar { it.uppercase() }.ifBlank { "Idle" }
}

private fun String.readableSyncError(): String = when (this) {
    "network_unavailable" -> "Network unavailable; sync is blocked"
    "airplane_mode" -> "Airplane mode is on; sync is blocked"
    "consent_required" -> "Wearable data access is required before sync"
    "device_disconnected" -> "Reconnect the wearable before syncing"
    else -> if (isBlank()) "" else "Sync temporarily unavailable"
}

private fun String.readableSummaryField(): String = when (this) {
    "blood_pressure_summary" -> "Blood pressure summary"
    "active_medications" -> "Current medication"
    "allergies" -> "Allergies"
    "conditions" -> "Active conditions"
    "full_history" -> "Full history"
    "insurance" -> "Insurance"
    else -> "Other information"
}

private fun String.readableDateRange(): String = when (this) {
    "last_3d" -> "Last 3 days"
    "last_7d" -> "Last 7 days"
    "last_30d" -> "Last 30 days"
    "all_history" -> "All history"
    else -> this
}

private fun String.readableStatus(): String = when (this) {
    "sent" -> "Sent"
    "pending" -> "Pending"
    else -> ifBlank { "Recorded" }
}

private fun String.readableHandleName(): String =
    replace("medication_handle_", "")
        .replace("care_contact_handle_", "")
        .replace("health_event_handle_", "")
        .replace("vital_reading_handle_", "")
        .replace("health_summary_handle_", "")
        .replace("share_receipt_handle_", "")
        .replace("_", " ")
        .split(" ")
        .filter { it.isNotBlank() && it != "handle" }
        .joinToString(" ") { word -> word.replaceFirstChar { it.uppercase() } }
        .ifBlank { "Related record" }

private fun String.defaultVitalUnit(): String = when (this) {
    "blood_pressure" -> "mmHg"
    "heart_rate" -> "bpm"
    "weight" -> "kg"
    "steps" -> "steps"
    "sleep" -> "hours"
    "blood_glucose" -> "mg/dL"
    "temperature" -> "°C"
    "oxygen_saturation" -> "%"
    else -> ""
}

private fun String.defaultVitalValue(): String = when (this) {
    "blood_pressure" -> "128/82"
    "heart_rate" -> "72"
    "weight" -> "78"
    "steps" -> "6200"
    "sleep" -> "7.1"
    else -> ""
}

private fun JSONObject.firstNonBlank(vararg keys: String): String? {
    keys.forEach { key ->
        val value = optString(key, "").takeIf { it.isNotBlank() }
        if (value != null) return value
    }
    return null
}

private fun String.looksTechnicalJson(): Boolean {
    val raw = trim()
    return raw.startsWith("{") && (raw.contains("\"source\"") || raw.contains("\"index\"") || raw.contains("_handle"))
}
