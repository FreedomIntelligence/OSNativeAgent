package com.phoneuse.mgaode.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

enum class RouteMode { DRIVING, TRANSIT, TAXI, WALKING, CYCLING, NAVIGATION }

/** Offline overview only. No road geometry, traffic or GPS position is fabricated. */
@Suppress("UNUSED_PARAMETER")
@Composable
fun FakeMapView(
    modifier: Modifier = Modifier,
    showRoute: Boolean = false,
    startLabel: String = "",
    endLabel: String = "",
    routeSeed: Int = 0,
    showLocationDot: Boolean = false,
    routeMode: RouteMode = RouteMode.DRIVING,
) {
    Box(modifier.background(Color(0xFFF1F3F5))) {
        if (showRoute) {
            Canvas(Modifier.fillMaxSize().padding(48.dp)) {
                val start = Offset(size.width * 0.1f, size.height * 0.4f)
                val end = Offset(size.width * 0.9f, size.height * 0.6f)
                drawLine(Color(0xFF9AA4AF), start, end, 4.dp.toPx(),
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(12.dp.toPx(), 8.dp.toPx())))
                drawCircle(Color(0xFF16866A), 7.dp.toPx(), start)
                drawCircle(Color(0xFFE3692D), 7.dp.toPx(), end)
            }
            Column(Modifier.align(Alignment.Center).fillMaxWidth().padding(horizontal = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                Text("$startLabel → $endLabel", color = Color(0xFF39434D), fontSize = 14.sp,
                    modifier = Modifier.background(Color.White.copy(alpha = 0.95f)).padding(8.dp))
                Text("起终点示意 · 无道路导航数据", color = Color(0xFF59636D), fontSize = 12.sp,
                    modifier = Modifier.background(Color.White.copy(alpha = 0.95f)).padding(4.dp))
            }
        } else {
            Text("地图暂不可用，请使用地点搜索", color = Color(0xFF59636D), fontSize = 13.sp,
                modifier = Modifier.align(Alignment.Center).padding(16.dp))
        }
    }
}
