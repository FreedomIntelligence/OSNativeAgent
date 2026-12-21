package com.phoneuse.mgaode.ui.screens

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import com.phoneuse.mgaode.data.GaodeDatabase
import com.phoneuse.mgaode.data.RouteTrafficPolicy
import com.phoneuse.mgaode.data.SeedLoader
import com.phoneuse.mgaode.data.WorldBus
import com.phoneuse.mgaode.ui.components.FakeMapView
import com.phoneuse.mgaode.ui.components.RouteMode
import com.google.gson.Gson
import com.phoneuse.mgaode.data.RouteSet

@Composable
fun NavigationScreen(
    navController: NavController,
    routeId: Int,
    startName: String = "",
    endName: String = "",
    mode: String = "驾车"
) {
    val context = LocalContext.current
    val db = remember { GaodeDatabase(context) }
    val worldVersion by WorldBus.version.collectAsState()
    val routeSet = remember(routeId) {
        navController.previousBackStackEntry?.savedStateHandle?.get<String>("route_preview")
            ?.let { runCatching { Gson().fromJson(it, RouteSet::class.java) }.getOrNull() }
            ?.takeIf { it.id == routeId }
            ?: SeedLoader.getRoutes(context).find { it.id == routeId }
    }

    // Find matching option for mode
    val modeKey = when (mode) {
        "驾车" -> "driving"
        "公共交通" -> "transit"
        "打车" -> "taxi"
        "步行" -> "walking"
        "骑行" -> "cycling"
        else -> "driving"
    }
    val matchingOption = routeSet?.options?.firstOrNull { it.mode == modeKey }
    val liveState = remember(worldVersion, routeId, modeKey) {
        db.getRouteLiveState(routeId, modeKey)
    }

    val displayStart = routeSet?.startName ?: startName.ifEmpty { "我的位置" }
    val displayEnd = routeSet?.endName ?: endName.ifEmpty { "目的地" }

    val duration = liveState?.let { "${it.etaMinutes}分钟" }
        ?: matchingOption?.duration ?: "暂无耗时估算"
    val distance = matchingOption?.distance ?: "距离未知"

    // Map route mode
    val mapRouteMode = when (mode) {
        "公共交通" -> RouteMode.TRANSIT
        "步行" -> RouteMode.WALKING
        "骑行" -> RouteMode.CYCLING
        "打车" -> RouteMode.TAXI
        else -> RouteMode.NAVIGATION
    }

    // Top bar colors and content per mode
    val topBarColor = when (mode) {
        "公共交通" -> Color(0xFF00B67A)
        "步行" -> Color(0xFF2D7CF6)
        "骑行" -> Color(0xFF4CAF50)
        "打车" -> Color(0xFF00C853)
        else -> Color(0xFF2D7CF6)
    }
    val topBarIcon = when (mode) {
        "公共交通" -> Icons.Default.DirectionsBus
        "步行" -> Icons.Default.DirectionsWalk
        "骑行" -> Icons.Default.DirectionsBike
        "打车" -> Icons.Default.LocalTaxi
        else -> Icons.Default.TurnRight
    }
    val topBarTitle = "路线概览"
    val topBarSubtitle = liveState?.incident
        ?: liveState?.let { RouteTrafficPolicy.trafficText(it.trafficLevel) }
        ?: "暂无实时路况与逐向导航数据"

    Column(modifier = Modifier.fillMaxSize()) {
        // Navigation instruction bar (mode-specific)
        Surface(
            color = topBarColor,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(topBarIcon, null, tint = Color.White, modifier = Modifier.size(32.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(topBarTitle, fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Color.White)
                }
                Text(topBarSubtitle, fontSize = 14.sp, color = Color.White.copy(alpha = 0.8f))
            }
        }

        // Map with navigation route (mode-specific route style)
        FakeMapView(
            modifier = Modifier.fillMaxWidth().weight(1f),
            showRoute = true,
            startLabel = displayStart,
            endLabel = displayEnd,
            routeSeed = routeId * 31 + displayStart.hashCode(),
            routeMode = mapRouteMode,
            showLocationDot = false
        )

        // Bottom info bar (mode-specific)
        Surface(
            color = Color.White,
            shadowElevation = 8.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = {
                    db.logEvent("exit_navigation", "route", routeId, "$mode|$displayStart->$displayEnd")
                    navController.popBackStack()
                }) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(Icons.Default.Close, "退出", tint = Color(0xFF999999))
                        Text("退出", fontSize = 10.sp, color = Color(0xFF999999))
                    }
                }

                Spacer(modifier = Modifier.weight(1f))

                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(duration, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                    Text(listOfNotNull(distance, matchingOption?.cost?.takeIf { it.isNotBlank() },
                        matchingOption?.description?.takeIf { it.isNotBlank() }).joinToString(" · "),
                        fontSize = 13.sp, color = Color(0xFF666666))
                    Text("路线估算 · 请以实际道路和标志为准", fontSize = 12.sp, color = Color(0xFF999999))
                }

                Spacer(modifier = Modifier.weight(1f))

                IconButton(onClick = {
                    db.logEvent("overview_route", "route", routeId, "$mode|$displayStart->$displayEnd")
                }) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(Icons.Default.Fullscreen, "全览", tint = Color(0xFF2D7CF6))
                        Text("全览", fontSize = 10.sp, color = Color(0xFF2D7CF6))
                    }
                }
            }
        }
    }
}
