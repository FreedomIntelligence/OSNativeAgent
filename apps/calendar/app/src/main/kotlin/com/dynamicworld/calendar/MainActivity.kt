package com.dynamicworld.calendar

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import android.content.Intent
import android.os.Bundle
import android.provider.CalendarContract
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material3.Icon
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.dynamicworld.calendar.database.CalendarDatabase
import com.dynamicworld.calendar.database.entities.CalendarSourceCatalog
import com.dynamicworld.calendar.ui.CalendarViewModel
import com.dynamicworld.calendar.ui.CreateEventScreen
import com.dynamicworld.calendar.ui.EventDetailScreen
import com.dynamicworld.calendar.ui.EventListScreen
import com.dynamicworld.calendar.ui.CalendarSearchScreen
import com.dynamicworld.calendar.ui.DayScheduleScreen
import com.dynamicworld.calendar.ui.MonthCalendarScreen
import com.dynamicworld.calendar.ui.WeekScheduleScreen
import com.dynamicworld.calendar.ui.CalendarSettingsScreen
import com.dynamicworld.designsystem.WorldAppKind
import com.dynamicworld.designsystem.WorldTheme

class MainActivity : ComponentActivity() {
    private var nextInsertRequestId = 0L
    private var insertRequest by mutableStateOf<CalendarInsertRequest?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        acceptPublicIntent(intent)
        setContent {
            WorldTheme(WorldAppKind.PRODUCTIVITY) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    CalendarApp(initialInsertRequest = insertRequest)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        acceptPublicIntent(intent)
    }

    private fun acceptPublicIntent(intent: Intent?) {
        val draft = CalendarInsertContract.fromIntent(intent) ?: return
        nextInsertRequestId += 1L
        insertRequest = CalendarInsertRequest(nextInsertRequestId, draft)
    }
}

internal data class CalendarInsertRequest(
    val requestId: Long,
    val draft: CalendarInsertDraft,
)

internal data class CalendarInsertDraft(
    val title: String,
    val startTime: Long,
    val endTime: Long,
    val location: String = "",
    val description: String = "",
    val sourceApp: String = "manual",
    val sourceReference: String = "",
)

/**
 * Bounded Android public-Intent projection for the visible event editor.
 * Delivery only prefills the form; the user/Agent must still press Save and
 * the normal CalendarDomainService performs the committed mutation/readback.
 */
internal object CalendarInsertContract {
    const val EXTRA_SOURCE_APP = "com.dynamicworld.calendar.extra.SOURCE_APP"
    const val EXTRA_SOURCE_REFERENCE = "com.dynamicworld.calendar.extra.SOURCE_REFERENCE"

    private val allowedSources = setOf("sms", "messages", "ticketbooking")
    private val safeReference = Regex("[A-Za-z0-9_.:-]{1,160}")

    internal fun normalizeSourceApp(raw: String?): String = raw
        .orEmpty().trim().lowercase().takeIf { it in allowedSources } ?: "manual"

    internal fun normalizeSourceReference(raw: String?, sourceApp: String): String = raw
        .orEmpty().trim().takeIf { sourceApp != "manual" && safeReference.matches(it) }
        .orEmpty()

    fun fromIntent(intent: Intent?): CalendarInsertDraft? {
        if (intent?.action != Intent.ACTION_INSERT) return null
        if (intent.data?.authority != CalendarContract.AUTHORITY) return null
        if (intent.data?.path?.startsWith("/events") != true) return null
        val title = intent.getStringExtra(CalendarContract.Events.TITLE)
            .orEmpty().trim()
        val start = intent.getLongExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, -1L)
        val end = intent.getLongExtra(CalendarContract.EXTRA_EVENT_END_TIME, -1L)
        if (title.isBlank() || end <= start || start < 0L) return null
        val sourceApp = normalizeSourceApp(intent.getStringExtra(EXTRA_SOURCE_APP))
        return CalendarInsertDraft(
            title = title.take(500),
            startTime = start,
            endTime = end,
            location = intent.getStringExtra(CalendarContract.Events.EVENT_LOCATION)
                .orEmpty().take(500),
            description = intent.getStringExtra(CalendarContract.Events.DESCRIPTION)
                .orEmpty().take(4_000),
            sourceApp = sourceApp,
            sourceReference = normalizeSourceReference(
                intent.getStringExtra(EXTRA_SOURCE_REFERENCE),
                sourceApp,
            ),
        )
    }
}

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
internal fun CalendarApp(initialInsertRequest: CalendarInsertRequest? = null) {
    val context = LocalContext.current
    val application = context.applicationContext as android.app.Application
    val navController = rememberNavController()
    val database = remember { CalendarDatabase.getDatabase(context) }
    val viewModel: CalendarViewModel = viewModel(
        factory = object : androidx.lifecycle.ViewModelProvider.Factory {
            override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T {
                @Suppress("UNCHECKED_CAST")
                return CalendarViewModel(application, database) as T
            }
        }
    )
    val systemState by viewModel.systemState.collectAsState()
    val worldNow by viewModel.worldNow.collectAsState()
    val defaultView by viewModel.defaultView.collectAsState()
    val weekStartSunday by viewModel.weekStartSunday.collectAsState()
    var activeInsertRequest by remember { mutableStateOf<CalendarInsertRequest?>(null) }
    var pendingCreateStart by remember { mutableStateOf<Long?>(null) }
    val switchView: (String) -> Unit = { target ->
        when (target) {
            "schedule" -> {
                if (!navController.popBackStack("event_list", inclusive = false)) {
                    navController.navigate("event_list")
                }
            }
            else -> navController.navigate("${target}_view") { launchSingleTop = true }
        }
    }
    Box(modifier = Modifier.fillMaxSize()) {
        if (worldNow <= 0L) {
            Box(
                modifier = Modifier.fillMaxSize().testTag("calendar_screen_loading"),
                contentAlignment = Alignment.Center,
            ) {
                Text("Syncing calendar time…", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            NavHost(
                navController = navController,
                startDestination = when (defaultView) {
                    "day" -> "day_view"
                    "week" -> "week_view"
                    "month" -> "month_view"
                    else -> "event_list"
                },
                modifier = Modifier.semantics { testTagsAsResourceId = true }
            ) {
                composable("event_list") {
                    val events by viewModel.events.collectAsState()
                    val sources by viewModel.sources.collectAsState()
                    val hiddenSources = sources.filterNot { it.visible }.map { it.source_id }.toSet()
                    EventListScreen(
                        events = events.filterNot { CalendarSourceCatalog.idFor(it.source_app) in hiddenSources },
                        sourceColors = sources.associate { it.source_id to it.color_argb },
                        sourceNames = sources.associate { it.source_id to it.display_name },
                        viewModel = viewModel,
                        onNavigateToCreate = {
                            activeInsertRequest = null
                            navController.navigate("create_event")
                        },
                        onOpenEvent = { event ->
                            navController.navigate("event_detail/${event.event_id}")
                        },
                        onNavigateToDay = { navController.navigate("day_view") },
                        onNavigateToMonth = { navController.navigate("month_view") },
                        onNavigateToSearch = { navController.navigate("calendar_search") },
                        onNavigateToSettings = { navController.navigate("calendar_settings") },
                        onSwitchView = switchView,
                    )
                }

                composable("calendar_search") {
                    val events by viewModel.events.collectAsState()
                    val sources by viewModel.sources.collectAsState()
                    val hiddenSources = sources.filterNot { it.visible }.map { it.source_id }.toSet()
                    CalendarSearchScreen(
                        events = events.filterNot { CalendarSourceCatalog.idFor(it.source_app) in hiddenSources },
                        sourceNames = sources.associate { it.source_id to it.display_name },
                        onNavigateBack = { navController.popBackStack() },
                        onOpenEvent = { event -> navController.navigate("event_detail/${event.event_id}") },
                    )
                }

                composable("day_view") {
                    val events by viewModel.events.collectAsState()
                    val sources by viewModel.sources.collectAsState()
                    val hiddenSources = sources.filterNot { it.visible }.map { it.source_id }.toSet()
                    DayScheduleScreen(
                        events = events.filterNot { CalendarSourceCatalog.idFor(it.source_app) in hiddenSources },
                        sourceColors = sources.associate { it.source_id to it.color_argb },
                        now = worldNow,
                        onNavigateBack = { navController.popBackStack() },
                        onOpenEvent = { event -> navController.navigate("event_detail/${event.event_id}") },
                        onCreateEvent = {
                            activeInsertRequest = null
                            navController.navigate("create_event")
                        },
                        onCreateEventAt = { startMillis ->
                            activeInsertRequest = null
                            pendingCreateStart = startMillis
                            navController.navigate("create_event")
                        },
                        onSwitchView = switchView,
                    )
                }

                composable("week_view") {
                    val events by viewModel.events.collectAsState()
                    val sources by viewModel.sources.collectAsState()
                    val hiddenSources = sources.filterNot { it.visible }.map { it.source_id }.toSet()
                    WeekScheduleScreen(
                        events = events.filterNot { CalendarSourceCatalog.idFor(it.source_app) in hiddenSources },
                        sourceColors = sources.associate { it.source_id to it.color_argb },
                        now = worldNow,
                        weekStartSunday = weekStartSunday,
                        onNavigateBack = { navController.popBackStack() },
                        onOpenEvent = { event -> navController.navigate("event_detail/${event.event_id}") },
                        onCreateEvent = {
                            activeInsertRequest = null
                            navController.navigate("create_event")
                        },
                        onCreateEventAt = { startMillis ->
                            activeInsertRequest = null
                            pendingCreateStart = startMillis
                            navController.navigate("create_event")
                        },
                        onSwitchView = switchView,
                    )
                }

                composable("month_view") {
                    val events by viewModel.events.collectAsState()
                    val sources by viewModel.sources.collectAsState()
                    val hiddenSources = sources.filterNot { it.visible }.map { it.source_id }.toSet()
                    MonthCalendarScreen(
                        events = events.filterNot { CalendarSourceCatalog.idFor(it.source_app) in hiddenSources },
                        sourceColors = sources.associate { it.source_id to it.color_argb },
                        now = worldNow,
                        weekStartSunday = weekStartSunday,
                        onNavigateBack = { navController.popBackStack() },
                        onOpenEvent = { event -> navController.navigate("event_detail/${event.event_id}") },
                        onCreateEvent = {
                            activeInsertRequest = null
                            navController.navigate("create_event")
                        },
                        onCreateEventAt = { startMillis ->
                            activeInsertRequest = null
                            pendingCreateStart = startMillis
                            navController.navigate("create_event")
                        },
                        onSwitchView = switchView,
                    )
                }

                composable("calendar_settings") {
                    val events by viewModel.events.collectAsState()
                    val sources by viewModel.sources.collectAsState()
                    val defaultView by viewModel.defaultView.collectAsState()
                    val weekStartSunday by viewModel.weekStartSunday.collectAsState()
                    val defaultReminder by viewModel.defaultReminderMinutes.collectAsState()
                    CalendarSettingsScreen(
                        events = events,
                        sources = sources,
                        defaultView = defaultView,
                        weekStartSunday = weekStartSunday,
                        defaultReminder = defaultReminder,
                        onToggleSource = viewModel::toggleSourceVisibility,
                        onUpdateSource = viewModel::updateSourceConfig,
                        onCreateSource = viewModel::createCalendarSource,
                        onSetDefaultView = { viewModel.setPreference(CalendarViewModel.PREF_DEFAULT_VIEW, it) },
                        onSetWeekStartSunday = {
                            viewModel.setPreference(CalendarViewModel.PREF_WEEK_START, if (it) "sunday" else "monday")
                        },
                        onSetDefaultReminder = { viewModel.setPreference(CalendarViewModel.PREF_DEFAULT_REMINDER, it.toString()) },
                        onNavigateBack = { navController.popBackStack() },
                    )
                }

                composable("event_detail/{eventId}") { backStackEntry ->
                    val eventId = backStackEntry.arguments?.getString("eventId")
                    val events by viewModel.events.collectAsState()
                    val event = events.firstOrNull { it.event_id == eventId }
                    if (event != null) {
                        EventDetailScreen(
                            event = event,
                            sourceColors = viewModel.sources.value.associate { it.source_id to it.color_argb },
                            sourceNames = viewModel.sources.value.associate { it.source_id to it.display_name },
                            viewModel = viewModel,
                            onNavigateBack = { navController.popBackStack() },
                            onEdit = { navController.navigate("edit_event/${event.event_id}") },
                        )
                    }
                }

                composable("create_event") {
                    val insertRequest = activeInsertRequest
                    val insertDraft = insertRequest?.draft
                    val prefilledStart = pendingCreateStart
                    CreateEventScreen(
                        viewModel = viewModel,
                        initialRequestId = insertRequest?.requestId
                            ?: (prefilledStart ?: 0L),
                        initialTitle = insertDraft?.title.orEmpty(),
                        initialStartTime = insertDraft?.startTime ?: prefilledStart,
                        initialEndTime = insertDraft?.endTime
                            ?: prefilledStart?.let { it + 3_600_000L },
                        initialLocation = insertDraft?.location.orEmpty(),
                        initialDescription = insertDraft?.description.orEmpty(),
                        initialSourceApp = insertDraft?.sourceApp ?: "manual",
                        initialSourceReference = insertDraft?.sourceReference.orEmpty(),
                        onNavigateBack = {
                            activeInsertRequest = null
                            pendingCreateStart = null
                            navController.popBackStack()
                        }
                    )
                }

                composable("edit_event/{eventId}") { backStackEntry ->
                    val eventId = backStackEntry.arguments?.getString("eventId")
                    val events by viewModel.events.collectAsState()
                    val event = events.firstOrNull { it.event_id == eventId }
                    if (event != null) {
                        CreateEventScreen(
                            viewModel = viewModel,
                            existingEvent = event,
                            onNavigateBack = { navController.popBackStack() },
                        )
                    }
                }
            }

            LaunchedEffect(initialInsertRequest?.requestId) {
                val request = initialInsertRequest ?: return@LaunchedEffect
                activeInsertRequest = request
                navController.navigate("create_event") {
                    launchSingleTop = true
                }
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
            OfflineCalendarBanner()
        }
    }
}

@Composable
private fun OfflineCalendarBanner() {
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp),
        shadowElevation = 4.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(Icons.Default.CloudOff, contentDescription = null)
            Column {
                Text("Calendar is offline", fontWeight = FontWeight.SemiBold)
                Text(
                    "Local events and reminders still work; external updates will sync later.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}
