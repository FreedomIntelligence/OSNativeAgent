package com.phoneuse.mgaode.ui.screens

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import com.phoneuse.mgaode.data.GaodeDatabase
import com.phoneuse.mgaode.data.GeoPoint
import com.phoneuse.mgaode.data.MapQueryPolicy
import com.phoneuse.mgaode.data.RouteOption
import com.phoneuse.mgaode.data.RoutePlanningPolicy
import com.phoneuse.mgaode.data.RouteSet
import com.phoneuse.mgaode.data.RouteTrafficPolicy
import com.phoneuse.mgaode.data.SeedLoader
import com.phoneuse.mgaode.data.WorldBus
import com.phoneuse.mgaode.ui.components.FakeMapView
import com.phoneuse.mgaode.ui.components.RouteMode
import com.phoneuse.mgaode.ui.location.rememberMapLocation
import java.net.URLEncoder
import android.content.Intent
import android.net.Uri
import com.google.gson.Gson
import com.phoneuse.mgaode.data.LocationOrigin

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RoutePlanningScreen(
    navController: NavController,
    initialStart: String = "",
    initialEnd: String = "",
    initialMode: String = "",
    initialDestination: GeoPoint? = null,
) {
    val context = LocalContext.current
    val db = remember { GaodeDatabase(context) }
    val worldVersion by WorldBus.version.collectAsState()
    var startText by remember { mutableStateOf(if (initialStart.isEmpty() || initialStart == "我的位置") "我的位置" else initialStart) }
    var endText by remember { mutableStateOf(initialEnd) }
    var selectedMode by remember { mutableStateOf(if (initialMode.isNotEmpty()) initialMode else "驾车") }
    var routeSet by remember { mutableStateOf<RouteSet?>(null) }
    var searched by remember { mutableStateOf(false) }
    var selectedOptionIdx by remember { mutableStateOf(0) }
    var routeSourceText by remember { mutableStateOf<String?>(null) }
    var rideOrigin by remember { mutableStateOf<GeoPoint?>(null) }
    var rideDestination by remember { mutableStateOf<GeoPoint?>(null) }
    var routeError by remember { mutableStateOf<String?>(null) }
    var endpointsEdited by remember { mutableStateOf(false) }
    val modes = listOf("驾车", "公共交通", "打车", "步行", "骑行")
    val snackbarHostState = remember { SnackbarHostState() }
    val usingCurrentLocation = startText.trim() == "我的位置"
    val deviceLocation = rememberMapLocation(requestPermission = usingCurrentLocation)
    val seedData = remember(worldVersion) { SeedLoader.load(context) }

    fun clearRoute() {
        searched = false
        routeSet = null
        routeSourceText = null
        routeError = null
        rideOrigin = null
        rideDestination = null
    }

    fun doSearch(requestedMode: String = selectedMode, logEvent: Boolean = true) {
        clearRoute()
        if (endText.isNotBlank()) {
            if (usingCurrentLocation) {
                if (deviceLocation.origin == LocationOrigin.SEED_FALLBACK) {
                    routeError = "暂时无法获取当前位置，请检查定位权限与系统定位，或手动填写起点。"
                    return
                }
                val unchangedDeepLinkDestination = initialDestination?.takeIf {
                    endText.trim() == initialEnd.trim()
                }
                val resolvedPlace = if (unchangedDeepLinkDestination == null) {
                    runCatching {
                        MapQueryPolicy.resolvePlace(
                            pois = seedData.pois,
                            query = endText,
                            origin = deviceLocation.point,
                            limit = 1,
                        ).firstOrNull()
                    }.getOrNull()
                } else {
                    null
                }
                val destination = unchangedDeepLinkDestination ?: resolvedPlace?.poi?.let {
                    GeoPoint(it.latitude, it.longitude)
                }
                if (destination != null) {
                    rideOrigin = deviceLocation.point
                    rideDestination = destination
                    val plan = RoutePlanningPolicy.fromCurrentLocation(
                        location = deviceLocation,
                        destination = destination,
                        destinationLabel = resolvedPlace?.poi?.name ?: endText.trim(),
                        requestedMode = requestedMode,
                        pois = seedData.pois,
                        routes = seedData.routes,
                    )
                    routeSet = plan.route
                    routeSourceText = plan.sourceText
                } else {
                    routeError = "无法识别终点，请修改地点名称后重试。"
                }
            } else {
                val plan = RoutePlanningPolicy.fromNamedPlaces(
                    start = startText,
                    end = endText,
                    requestedMode = requestedMode,
                    pois = seedData.pois,
                    routes = seedData.routes,
                )
                if (plan == null) {
                    routeError = "无法识别起点或终点，请修改地点名称后重试。"
                } else {
                    routeSet = plan.route
                    routeSourceText = plan.sourceText
                    rideOrigin = MapQueryPolicy.resolvePlace(seedData.pois, startText, limit = 1)
                        .firstOrNull()?.poi?.let { GeoPoint(it.latitude, it.longitude) }
                    rideDestination = MapQueryPolicy.resolvePlace(seedData.pois, endText, limit = 1)
                        .firstOrNull()?.poi?.let { GeoPoint(it.latitude, it.longitude) }
                }
            }
            searched = routeSet != null
            selectedOptionIdx = 0
            if (searched && logEvent) {
                db.logEvent("route_plan", "route", routeSet!!.id, "${startText}->${endText}|$requestedMode")
            }
        } else {
            routeError = "请输入终点。"
        }
    }

    // Re-plan a deep-linked current-location route when a framework fix replaces fallback.
    LaunchedEffect(initialEnd, initialDestination, deviceLocation, worldVersion) {
        if (searched || (!endpointsEdited && initialEnd.isNotBlank())) {
            doSearch(logEvent = false)
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding).background(Color.White)) {
            // Top bar with start/end inputs
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color.White)
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(Icons.Default.ArrowBack, "返回")
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        // Start input
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(12.dp)
                                    .background(Color(0xFF00B67A), RoundedCornerShape(6.dp))
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            OutlinedTextField(
                                value = startText,
                                onValueChange = { startText = it; endpointsEdited = true; clearRoute() },
                                modifier = Modifier.fillMaxWidth(),
                                placeholder = { Text("输入起点") },
                                singleLine = true,
                                colors = TextFieldDefaults.outlinedTextFieldColors(
                                    unfocusedBorderColor = Color.Transparent,
                                    focusedBorderColor = Color.Transparent
                                ),
                                textStyle = LocalTextStyle.current.copy(fontSize = 15.sp)
                            )
                        }
                        Divider(modifier = Modifier.padding(start = 20.dp))
                        // End input
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(12.dp)
                                    .background(Color(0xFFE53935), RoundedCornerShape(6.dp))
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            OutlinedTextField(
                                value = endText,
                                onValueChange = { endText = it; endpointsEdited = true; clearRoute() },
                                modifier = Modifier.fillMaxWidth(),
                                placeholder = { Text("输入终点") },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                keyboardActions = KeyboardActions(onSearch = { doSearch() }),
                                colors = TextFieldDefaults.outlinedTextFieldColors(
                                    unfocusedBorderColor = Color.Transparent,
                                    focusedBorderColor = Color.Transparent
                                ),
                                textStyle = LocalTextStyle.current.copy(fontSize = 15.sp)
                            )
                        }
                    }
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        IconButton(onClick = {
                            val tmp = startText; startText = endText; endText = tmp
                            endpointsEdited = true
                            clearRoute()
                        }) {
                            Icon(Icons.Default.SwapVert, "交换", tint = Color(0xFF2D7CF6))
                        }
                        TextButton(onClick = { doSearch() }) {
                            Text("搜索", color = Color(0xFF2D7CF6), fontSize = 13.sp)
                        }
                    }
                }
            }

            // Mode tabs
            ScrollableTabRow(
                selectedTabIndex = modes.indexOf(selectedMode).coerceAtLeast(0),
                containerColor = Color.White,
                edgePadding = 8.dp
            ) {
                modes.forEach { mode ->
                    Tab(
                        selected = selectedMode == mode,
                        onClick = {
                            selectedMode = mode
                            selectedOptionIdx = 0
                            if (searched) {
                                doSearch(requestedMode = mode, logEvent = false)
                            }
                        },
                        text = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    when (mode) {
                                        "驾车" -> Icons.Default.DirectionsCar
                                        "公共交通" -> Icons.Default.DirectionsBus
                                        "打车" -> Icons.Default.LocalTaxi
                                        "步行" -> Icons.Default.DirectionsWalk
                                        "骑行" -> Icons.Default.DirectionsBike
                                        else -> Icons.Default.DirectionsCar
                                    },
                                    mode,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(mode, fontSize = 14.sp)
                            }
                        }
                    )
                }
            }

            Divider()

            routeError?.let { message ->
                Text(message, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    color = MaterialTheme.colorScheme.error)
            }

            if (!searched) {
                // Map without route
                Box(modifier = Modifier.fillMaxSize()) {
                    FakeMapView(modifier = Modifier.fillMaxSize(), showLocationDot = true)
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Surface(
                            color = Color.White.copy(alpha = 0.85f),
                            shape = RoundedCornerShape(12.dp),
                            shadowElevation = 2.dp
                        ) {
                            Text("输入起点和终点后搜索路线", modifier = Modifier.padding(16.dp, 10.dp), color = Color(0xFF999999))
                        }
                    }
                }
            } else {
                // Map with route - mode affects path + style
                val mapMode = when (selectedMode) {
                    "驾车" -> RouteMode.DRIVING
                    "公共交通" -> RouteMode.TRANSIT
                    "打车" -> RouteMode.TAXI
                    "步行" -> RouteMode.WALKING
                    "骑行" -> RouteMode.CYCLING
                    else -> RouteMode.DRIVING
                }
                FakeMapView(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    showRoute = true,
                    startLabel = routeSet!!.startName,
                    endLabel = routeSet!!.endName,
                    routeSeed = routeSet!!.id * 31 + startText.hashCode(),
                    routeMode = mapMode,
                    showLocationDot = false
                )

                routeSourceText?.let { source ->
                    Text(
                        source,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                        color = Color(0xFF666666),
                        fontSize = 13.sp,
                    )
                }

                // Route options
                val modeMapping = mapOf(
                    "驾车" to "driving", "公共交通" to "transit",
                    "打车" to "taxi", "步行" to "walking", "骑行" to "cycling"
                )
                val filteredOptions = routeSet!!.options.filter {
                    it.mode == (modeMapping[selectedMode] ?: "driving")
                }
                val modeKey = modeMapping[selectedMode] ?: "driving"
                val liveState = remember(worldVersion, routeSet!!.id, modeKey) {
                    db.getRouteLiveState(routeSet!!.id, modeKey)
                }
                val displayOptions = if (liveState == null) filteredOptions else
                    RouteTrafficPolicy.effectiveOptions(
                        filteredOptions, modeKey, liveState.etaMinutes,
                        liveState.trafficLevel, liveState.incident,
                    )

                if (displayOptions.isNotEmpty()) {
                    if (liveState != null) {
                        Text(
                            "${RouteTrafficPolicy.trafficText(liveState.trafficLevel)} · " +
                                "预计${liveState.etaMinutes}分钟",
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                            color = if (liveState.trafficLevel == RouteTrafficPolicy.CONGESTED) {
                                Color(0xFFE53935)
                            } else {
                                Color(0xFF666666)
                            },
                            fontSize = 13.sp
                        )
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        displayOptions.forEachIndexed { idx, opt ->
                            RouteOptionCard(
                                opt = opt,
                                selected = idx == selectedOptionIdx,
                                onClick = { selectedOptionIdx = idx }
                            )
                        }
                    }
                } else {
                    Text(
                        "暂无${selectedMode}路线",
                        modifier = Modifier.padding(16.dp),
                        color = Color(0xFF999999)
                    )
                }

                // Start navigation button
                Button(
                    onClick = {
                        if (selectedMode == "打车") {
                            val origin = rideOrigin
                            val destination = rideDestination
                            if (origin != null && destination != null) {
                                val uri = Uri.Builder().scheme("mdidi").authority("ride")
                                    .appendQueryParameter("from_lat", origin.latitude.toString())
                                    .appendQueryParameter("from_lng", origin.longitude.toString())
                                    .appendQueryParameter("to_lat", destination.latitude.toString())
                                    .appendQueryParameter("to_lng", destination.longitude.toString()).build()
                                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, uri)) }
                                    .onFailure { routeError = "无法打开叫车应用，请先安装滴滴出行。" }
                            } else routeError = "上车点或目的地坐标不可用，请重新选择。"
                        } else {
                            db.logEvent("view_route", "route", routeSet!!.id, "$selectedMode|${startText}->${endText}")
                            // Carry the chosen quote, including computed routes absent from the offline catalog.
                            val selected = displayOptions.getOrNull(selectedOptionIdx)
                            navController.currentBackStackEntry?.savedStateHandle?.set("route_preview",
                                Gson().toJson(routeSet!!.copy(options = listOfNotNull(selected))))
                            val s = URLEncoder.encode(routeSet!!.startName, "UTF-8")
                            val e = URLEncoder.encode(routeSet!!.endName, "UTF-8")
                            val m = URLEncoder.encode(selectedMode, "UTF-8")
                            navController.navigate("navigation/${routeSet!!.id}?start=$s&end=$e&mode=$m")
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2D7CF6)),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text(if (selectedMode == "打车") "去滴滴确认车型和价格" else "查看路线", fontSize = 16.sp)
                }
            }
        }
    }
}

@Composable
private fun RouteOptionCard(opt: RouteOption, selected: Boolean = false, onClick: () -> Unit = {}) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(1.5.dp, if (selected) Color(0xFF2D7CF6) else Color(0xFFE0E0E0)),
        color = if (selected) Color(0xFFF0F5FF) else Color.White,
        modifier = Modifier.width(120.dp).clickable { onClick() }
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(opt.duration, fontSize = 16.sp, fontWeight = FontWeight.Bold,
                color = if (selected) Color(0xFF2D7CF6) else Color.Unspecified)
            Text(opt.distance, fontSize = 12.sp, color = Color(0xFF666666))
            if (opt.cost.isNotEmpty()) {
                Text(opt.cost, fontSize = 12.sp, color = Color(0xFF2D7CF6))
            }
            if (opt.trafficLights > 0) {
                Text("红绿灯${opt.trafficLights}", fontSize = 11.sp, color = Color(0xFF999999))
            }
            Text(opt.description, fontSize = 11.sp, color = Color(0xFF999999))
        }
    }
}
