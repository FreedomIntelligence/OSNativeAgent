package com.phoneuse.mdidi.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Chat
import androidx.compose.material.icons.filled.Phone
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import com.phoneuse.mdidi.data.AppDatabase
import com.phoneuse.mdidi.data.RideStatePolicy
import com.phoneuse.mdidi.data.WorldBus
import com.phoneuse.mdidi.ui.components.FakeMapView
import com.phoneuse.mdidi.ui.theme.AppColors

@Composable
fun RideInProgressScreen(navController: NavController, orderId: Int) {
    val context = LocalContext.current
    val db = remember { AppDatabase(context) }
    val worldVersion by WorldBus.version.collectAsState()
    val order = remember(worldVersion, orderId) { db.getRideOrder(orderId) }

    if (order == null) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("订单不存在", fontSize = 18.sp, fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.height(12.dp))
                OutlinedButton(onClick = { navController.popBackStack() }) { Text("返回") }
            }
        }
        return
    }

    val driverName = order.driverName?.takeIf { it.isNotBlank() }
    val carNumber = order.carNumber?.takeIf { it.isNotBlank() }
    val hasDriver = driverName != null
    val routeSeed = (order.fromName + order.toName).hashCode()
    val canCancel = RideStatePolicy.canTransition(order.status, RideStatePolicy.CANCELLED)
    var showCancelDialog by remember { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxSize().background(Color.White)) {
        Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
            FakeMapView(
                modifier = Modifier.fillMaxSize(),
                showRoute = true,
                startLabel = order.fromName,
                endLabel = order.toName,
                routeSeed = routeSeed,
                showLocationDot = false,
                showCarAnimation = hasDriver,
                carProgress = order.routeProgress / 100f
            )
            IconButton(
                onClick = { navController.popBackStack() },
                modifier = Modifier.align(Alignment.TopStart).padding(8.dp)
            ) {
                Icon(
                    Icons.Filled.ArrowBack,
                    contentDescription = "返回",
                    modifier = Modifier.size(36.dp).clip(CircleShape).background(Color.White).padding(6.dp)
                )
            }
            RideStatePolicy.liveEtaMinutes(order.status, order.etaMinutes)?.let { eta ->
                Box(
                    modifier = Modifier.align(Alignment.TopEnd).padding(12.dp)
                        .clip(RoundedCornerShape(8.dp)).background(AppColors.Primary)
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text(
                        if (eta == 0) "已到达" else "预计${eta}分钟",
                        color = Color.White,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }

        Column(modifier = Modifier.fillMaxWidth().background(Color.White).padding(16.dp)) {
            Text(
                RideStatePolicy.statusText(order.status, order.booking),
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                color = AppColors.TextPrimary
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                listOfNotNull(order.vehicleType, carNumber).joinToString(" · "),
                fontSize = 14.sp,
                color = AppColors.TextSecondary
            )
            if (order.booking.kind != "immediate") {
                Text("${order.booking.label()} · ${order.booking.timeText()}",
                    fontSize = 13.sp, color = AppColors.TextSecondary)
            }
            if (order.driverLat != null && order.driverLng != null) {
                Text(
                    "司机位置 %.5f, %.5f · 路程 ${order.routeProgress}%%".format(order.driverLat, order.driverLng),
                    fontSize = 12.sp,
                    color = AppColors.TextSecondary
                )
            }

            Spacer(modifier = Modifier.height(12.dp))
            Divider(color = AppColors.Divider)
            Spacer(modifier = Modifier.height(12.dp))

            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier.size(48.dp).clip(CircleShape).background(AppColors.Surface),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        driverName?.take(1) ?: "候",
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                        color = AppColors.TextPrimary
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(driverName ?: "等待司机接单", fontSize = 16.sp, fontWeight = FontWeight.Medium)
                    Text(
                        "状态：${order.status}",
                        fontSize = 13.sp,
                        color = AppColors.TextSecondary
                    )
                }
                IconButton(
                    onClick = { navController.navigate("service_placeholder/拨打电话") },
                    enabled = hasDriver
                ) {
                    Icon(Icons.Filled.Phone, contentDescription = "联系司机", tint = AppColors.Primary)
                }
                IconButton(onClick = { navController.navigate("messages") }, enabled = hasDriver) {
                    Icon(Icons.Filled.Chat, contentDescription = "发消息", tint = AppColors.Primary)
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                    .background(AppColors.Surface).padding(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("起点  ${order.fromName}", fontSize = 14.sp)
                    Spacer(modifier = Modifier.height(4.dp))
                    Text("终点  ${order.toName}", fontSize = 14.sp)
                }
                Text(
                    "¥${String.format("%.1f", order.price)}",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold
                )
            }

            Spacer(modifier = Modifier.height(12.dp))
            if (canCancel) {
                TextButton(
                    onClick = { showCancelDialog = true },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("取消行程", color = MaterialTheme.colorScheme.error) }
                Spacer(modifier = Modifier.height(4.dp))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(
                    onClick = { navController.navigate("order_list") },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(24.dp)
                ) { Text("查看订单") }
                Button(
                    onClick = {
                        navController.navigate("home") { popUpTo("home") { inclusive = true } }
                    },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(containerColor = AppColors.Primary),
                    shape = RoundedCornerShape(24.dp)
                ) { Text("返回首页") }
            }
        }
    }

    if (showCancelDialog) {
        AlertDialog(
            onDismissRequest = { showCancelDialog = false },
            title = { Text("取消行程？") },
            text = { Text("取消后将不能继续本次行程。") },
            confirmButton = {
                TextButton(onClick = {
                    db.cancelRideOrder(order.id, "用户从行程页取消")
                    WorldBus.bump()
                    showCancelDialog = false
                }) { Text("确认取消", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { showCancelDialog = false }) { Text("保留行程") }
            },
        )
    }
}
