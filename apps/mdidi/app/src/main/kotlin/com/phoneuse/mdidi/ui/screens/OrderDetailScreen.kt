package com.phoneuse.mdidi.ui.screens

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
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
import com.phoneuse.mdidi.data.SeedLoader
import com.phoneuse.mdidi.data.WorldBus
import com.phoneuse.mdidi.ui.theme.AppColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OrderDetailScreen(navController: NavController, orderId: Int) {
    val context = LocalContext.current
    // DMW C2 adaptation: re-read the database when the world state
    // changes (RESET/INJECT bumps WorldBus), without an app restart.
    val worldVersion by WorldBus.version.collectAsState()
    val seedOrder = remember(worldVersion) { SeedLoader.getOrder(context, orderId) }
    val db = remember { AppDatabase(context) }
    // Try seed first, then DB user orders
    val userOrder = remember(worldVersion) {
        if (seedOrder == null) db.getUserOrders().find { it.id.toInt() == orderId } else null
    }
    val order = remember(worldVersion) {
        seedOrder ?: userOrder?.let {
            com.phoneuse.mdidi.data.Order(
                id = it.id.toInt(), serviceType = it.serviceType, vehicleType = it.vehicleType,
                fromName = it.fromName, fromAddress = it.fromAddress,
                toName = it.toName, toAddress = it.toAddress,
                price = it.price, driverName = it.driverName ?: "待分配",
                driverPhone = "", carModel = "", carNumber = it.carNumber ?: "",
                status = it.status, date = "刚刚", duration = "", distance = "", rating = 0
            )
        }
    }
    var existingRating by remember { mutableStateOf(db.getRating(orderId)) }
    var showRatingDialog by remember { mutableStateOf(false) }
    var ratingValue by remember { mutableStateOf(5) }
    var ratingContent by remember { mutableStateOf("") }

    if (order == null) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("订单不存在")
        }
        return
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("行程详情") },
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.White)
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
        ) {
            // Status
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(AppColors.Green)
                    .padding(16.dp)
            ) {
                Text(order.status, fontSize = 18.sp, color = Color.White, fontWeight = FontWeight.Bold)
            }

            userOrder?.let { Text("${it.booking.label()} · ${it.booking.timeText()}", modifier = Modifier.padding(16.dp)) }

            // Route info
            if (com.phoneuse.mdidi.data.RideStatePolicy.canTransition(order.status, com.phoneuse.mdidi.data.RideStatePolicy.CANCELLED)) {
                OutlinedButton(
                    onClick = { navController.navigate("ride_in_progress/$orderId") },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                ) {
                    Text("管理当前行程 / 取消行程")
                }
            }
            Column(modifier = Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(modifier = Modifier.size(8.dp).clip(CircleShape).background(AppColors.Green))
                    Spacer(modifier = Modifier.width(12.dp))
                    Column {
                        Text(order.fromName, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                        Text(order.fromAddress, fontSize = 12.sp, color = AppColors.TextSecondary)
                    }
                }
                Box(
                    modifier = Modifier
                        .padding(start = 3.dp)
                        .width(2.dp)
                        .height(24.dp)
                        .background(AppColors.Divider)
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(modifier = Modifier.size(8.dp).clip(CircleShape).background(AppColors.Primary))
                    Spacer(modifier = Modifier.width(12.dp))
                    Column {
                        Text(order.toName, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                        Text(order.toAddress, fontSize = 12.sp, color = AppColors.TextSecondary)
                    }
                }
            }

            Divider(color = AppColors.Divider, thickness = 8.dp)

            // Order details
            Column(modifier = Modifier.padding(16.dp)) {
                Text("行程信息", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.height(12.dp))

                DetailRow("服务类型", "${order.serviceType} · ${order.vehicleType}")
                DetailRow("行程时间", order.date)
                DetailRow("行程距离", order.distance)
                DetailRow("行程时长", order.duration)
                DetailRow("费用", "¥${String.format("%.1f", order.price)}")
            }

            Divider(color = AppColors.Divider, thickness = 8.dp)

            // Driver info
            Column(modifier = Modifier.padding(16.dp)) {
                Text("司机信息", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.height(12.dp))

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .background(AppColors.Surface),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(order.driverName.take(1), fontSize = 20.sp, fontWeight = FontWeight.Bold)
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Column {
                        Text(order.driverName, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                        Text("${order.carModel} · ${order.carNumber}", fontSize = 13.sp,
                            color = AppColors.TextSecondary)
                        Text(order.driverPhone, fontSize = 13.sp, color = AppColors.TextSecondary)
                    }
                }
            }

            Divider(color = AppColors.Divider, thickness = 8.dp)

            // Rating section
            Column(modifier = Modifier.padding(16.dp)) {
                Text("评价", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.height(12.dp))

                if (existingRating != null) {
                    Row {
                        repeat(existingRating!!.rating) {
                            Icon(Icons.Filled.Star, contentDescription = null,
                                tint = AppColors.Primary, modifier = Modifier.size(24.dp))
                        }
                        repeat(5 - existingRating!!.rating) {
                            Icon(Icons.Filled.StarBorder, contentDescription = null,
                                tint = AppColors.TextSecondary, modifier = Modifier.size(24.dp))
                        }
                    }
                    if (!existingRating!!.content.isNullOrEmpty()) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(existingRating!!.content!!, fontSize = 13.sp, color = AppColors.TextSecondary)
                    }
                    Text("已评价", fontSize = 12.sp, color = AppColors.Green,
                        modifier = Modifier.padding(top = 4.dp))
                } else if (order.rating > 0) {
                    Row {
                        repeat(order.rating) {
                            Icon(Icons.Filled.Star, contentDescription = null,
                                tint = AppColors.Primary, modifier = Modifier.size(24.dp))
                        }
                        repeat(5 - order.rating) {
                            Icon(Icons.Filled.StarBorder, contentDescription = null,
                                tint = AppColors.TextSecondary, modifier = Modifier.size(24.dp))
                        }
                    }
                } else {
                    Button(
                        onClick = { showRatingDialog = true },
                        colors = ButtonDefaults.buttonColors(containerColor = AppColors.Primary),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text("评价司机")
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // Action buttons
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedButton(
                    onClick = { navController.navigate("messages") },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("联系客服")
                }
                Button(
                    onClick = { navController.navigate("coupons") },
                    colors = ButtonDefaults.buttonColors(containerColor = AppColors.Primary),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("开发票")
                }
            }
            Spacer(modifier = Modifier.height(32.dp))
        }
    }

    // Rating dialog
    if (showRatingDialog) {
        AlertDialog(
            onDismissRequest = { showRatingDialog = false },
            title = { Text("评价${order.driverName}") },
            text = {
                Column {
                    Row {
                        (1..5).forEach { star ->
                            IconButton(onClick = { ratingValue = star }) {
                                Icon(
                                    if (star <= ratingValue) Icons.Filled.Star else Icons.Filled.StarBorder,
                                    contentDescription = "$star 星",
                                    tint = if (star <= ratingValue) AppColors.Primary else AppColors.TextSecondary,
                                    modifier = Modifier.size(32.dp)
                                )
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedTextField(
                        value = ratingContent,
                        onValueChange = { ratingContent = it },
                        placeholder = { Text("写点评价吧（选填）") },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 2
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        db.addRating(orderId, order.driverName, ratingValue,
                            ratingContent.ifBlank { null })
                        existingRating = db.getRating(orderId)
                        showRatingDialog = false
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = AppColors.Primary)
                ) {
                    Text("提交")
                }
            },
            dismissButton = {
                TextButton(onClick = { showRatingDialog = false }) { Text("取消") }
            }
        )
    }
}

@Composable
private fun DetailRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, fontSize = 14.sp, color = AppColors.TextSecondary)
        Text(value, fontSize = 14.sp, color = AppColors.TextPrimary)
    }
}
