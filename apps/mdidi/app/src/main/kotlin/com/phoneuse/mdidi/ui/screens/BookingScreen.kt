package com.phoneuse.mdidi.ui.screens

import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.phoneuse.mdidi.data.RideBooking
import com.phoneuse.mdidi.data.SeedLoader
import java.util.Calendar
import java.util.TimeZone

/** Explicit form state is passed to vehicle selection, never inferred from
 * whichever home page happened to be underneath the booking screen. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BookingScreen(navController: NavController, initialTab: Int = 0) {
    val context = LocalContext.current
    val locations = remember { SeedLoader.getLocations(context) }
    val state = navController.currentBackStackEntry!!.savedStateHandle
    val fromId by state.getStateFlow("from_id", 0).collectAsState()
    val toId by state.getStateFlow("to_id", 0).collectAsState()
    val tab by state.getStateFlow("booking_tab", initialTab.coerceIn(0, 2)).collectAsState()
    val kind by state.getStateFlow("airport_kind", "airport_dropoff").collectAsState()
    val scheduledAt by state.getStateFlow("scheduled_at", 0L).collectAsState()
    val airportId by state.getStateFlow("airport_id", 0).collectAsState()
    val zone = remember { TimeZone.getDefault().id }
    var showPicker by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val from = locations.find { it.id == fromId }
    val to = locations.find { it.id == toId }
    val airports = locations.filter { it.category == "airport" }
    val airport = airports.find { it.id == airportId }
    val booking = RideBooking(if (tab == 0) "scheduled" else kind,
        scheduledAt.takeIf { it != 0L }, zone, if (tab == 1) airport?.name.orEmpty() else "")

    Scaffold(topBar = {
        TopAppBar(title = { Text("预约用车") }, navigationIcon = {
            IconButton(onClick = { navController.popBackStack() }) { Icon(Icons.Default.ArrowBack, "返回") }
        })
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).padding(16.dp).verticalScroll(rememberScrollState())) {
            TabRow(selectedTabIndex = tab) {
                listOf("预约打车", "接送机", "包车").forEachIndexed { index, title ->
                    Tab(selected = tab == index, onClick = { state["booking_tab"] = index }, text = { Text(title) })
                }
            }
            Spacer(Modifier.height(16.dp))
            if (tab == 2) {
                Text("当前版本不提供包车计时、包天和专属车型服务。请选择预约打车或接送机。")
            } else {
                if (tab == 1) {
                    Row {
                        listOf("airport_pickup" to "去机场接您", "airport_dropoff" to "送您去机场").forEach { (value, label) ->
                            FilterChip(selected = kind == value, onClick = { state["airport_kind"] = value }, label = { Text(label) })
                            Spacer(Modifier.width(8.dp))
                        }
                    }
                }
                ListItem(headlineContent = { Text("用车时间") }, supportingContent = { Text(booking.timeText()) },
                    modifier = Modifier.clickable { showPicker = true })
                if (tab == 1 && scheduledAt != 0L) TextButton(onClick = { state["scheduled_at"] = 0L }) { Text("改为现在出发") }
                ListItem(headlineContent = { Text(if (tab == 1 && kind == "airport_pickup") "接机后目的地" else "上车地点") },
                    supportingContent = { Text(from?.name ?: "请选择地点") },
                    modifier = Modifier.clickable { navController.navigate("location_search/booking_from") })
                if (tab == 0) {
                    ListItem(headlineContent = { Text("目的地") }, supportingContent = { Text(to?.name ?: "请选择目的地") },
                        modifier = Modifier.clickable { navController.navigate("location_search/booking_to") })
                } else {
                    Text("机场／航站楼")
                    airports.forEach { item ->
                        Row {
                            RadioButton(selected = airportId == item.id, onClick = { state["airport_id"] = item.id })
                            TextButton(onClick = { state["airport_id"] = item.id }) { Text(item.name) }
                        }
                    }
                    Text("按所选航站楼预约；航班动态不会自动同步，请在航班变化后修改或取消订单。")
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                Spacer(Modifier.height(16.dp))
                Button(onClick = {
                    runCatching {
                        booking.validate(System.currentTimeMillis())
                        val origin = if (tab == 1 && kind == "airport_pickup") airport else from
                        val destination = if (tab == 1) { if (kind == "airport_pickup") from else airport } else to
                        require(origin != null && destination != null) { "请选择完整的上车地点和目的地" }
                        require(origin.id != destination.id) { "上车地点和目的地不能相同" }
                        navController.navigate("vehicle_booking/${origin.id}/${destination.id}/${booking.kind}" +
                            "?scheduled_at=${booking.scheduledAt ?: 0L}&timezone=${Uri.encode(zone)}")
                    }.onFailure { error = it.message ?: "无法预约" }
                }, modifier = Modifier.fillMaxWidth()) { Text("选择车型") }
            }
        }
    }
    if (showPicker) BookingTimeDialog(onDismiss = { showPicker = false }, onConfirm = {
        state["scheduled_at"] = it; showPicker = false
    })
}

@Composable
private fun BookingTimeDialog(onDismiss: () -> Unit, onConfirm: (Long) -> Unit) {
    val baseline = remember { Calendar.getInstance() }
    var day by remember { mutableStateOf(0) }
    var hourText by remember { mutableStateOf(baseline.get(Calendar.HOUR_OF_DAY).toString()) }
    var minuteText by remember { mutableStateOf("00") }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("选择用车时间（${baseline.timeZone.id}）") },
        text = { Column {
            Text("日期：未来第 $day 天（0 为今天）")
            Row { TextButton(onClick = { day = (day - 1).coerceAtLeast(0) }) { Text("前一天") }
                TextButton(onClick = { day = (day + 1).coerceAtMost(30) }) { Text("后一天") } }
            OutlinedTextField(value = hourText, onValueChange = { hourText = it }, label = { Text("小时 0–23") })
            OutlinedTextField(value = minuteText, onValueChange = { minuteText = it }, label = { Text("分钟 0–59") })
            val candidate = (baseline.clone() as Calendar).apply {
                add(Calendar.DAY_OF_YEAR, day); set(Calendar.HOUR_OF_DAY, hourText.toIntOrNull() ?: 0); set(Calendar.MINUTE, minuteText.toIntOrNull() ?: 0)
                set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            }
            Text(java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.CHINA).format(candidate.time))
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        } }, confirmButton = { TextButton(onClick = {
            val candidate = (baseline.clone() as Calendar).apply {
                isLenient = false
                add(Calendar.DAY_OF_YEAR, day); set(Calendar.HOUR_OF_DAY, hourText.toIntOrNull() ?: 0); set(Calendar.MINUTE, minuteText.toIntOrNull() ?: 0)
                set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            }
            runCatching {
                require(hourText.toIntOrNull() in 0..23 && minuteText.toIntOrNull() in 0..59) { "请输入有效的小时和分钟" }
                val epoch = candidate.timeInMillis
                require(epoch > System.currentTimeMillis()) { "请选择未来时间" }
                onConfirm(epoch)
            }.onFailure { error = it.message }
        }) { Text("确认") } }, dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } })
}
