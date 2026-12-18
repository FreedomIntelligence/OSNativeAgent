package com.phoneuse.mdidi.ui.screens

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.phoneuse.mdidi.data.AppDatabase
import com.phoneuse.mdidi.data.SeedLoader
import com.phoneuse.mdidi.data.WorldBus
import com.phoneuse.mdidi.ui.theme.AppColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OrderListScreen(navController: NavController, initialFilter: String = "全部") {
    val context = LocalContext.current
    // DMW C2 adaptation: re-read the database when the world state
    // changes (RESET/INJECT bumps WorldBus), without an app restart.
    val worldVersion by WorldBus.version.collectAsState()
    val seedOrders = remember(worldVersion) { SeedLoader.getOrders(context) }
    val db = remember { AppDatabase(context) }
    var userOrders by remember { mutableStateOf(emptyList<AppDatabase.UserOrder>()) }
    LaunchedEffect(worldVersion) {
        withContext(Dispatchers.IO) { userOrders = db.getUserOrders() }
    }

    var showFilter by remember { mutableStateOf(false) }
    var filterType by remember { mutableStateOf("全部") }
    val serviceTypes = listOf("全部", "打车", "拼车", "顺风车", "代驾", "骑行", "加油", "公交地铁", "送货", "租车")

    // Status filter (for "待出发"/"待支付" entry from profile)
    var statusFilter by remember { mutableStateOf(initialFilter) }
    val statusTabs = listOf("全部", "待出发", "待支付", "已完成")

    val filteredSeedOrders = remember(seedOrders, filterType, statusFilter) {
        var orders = seedOrders
        if (filterType != "全部") orders = orders.filter { it.serviceType == filterType }
        if (statusFilter != "全部") orders = orders.filter { it.status == statusFilter }
        orders
    }
    val filteredUserOrders = remember(statusFilter, userOrders) {
        if (statusFilter == "全部") userOrders
        else userOrders.filter { it.status == statusFilter }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("订单", fontWeight = FontWeight.Medium) },
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    IconButton(onClick = { showFilter = !showFilter }) {
                        Icon(Icons.Filled.FilterList, contentDescription = "筛选")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.White)
            )
        }
    ) { padding ->
        Column(modifier = Modifier.padding(padding)) {
            // Filter chips
            if (showFilter) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color.White)
                        .padding(16.dp)
                ) {
                    Text("按服务类型选择", fontWeight = FontWeight.Medium, fontSize = 14.sp)
                    Spacer(modifier = Modifier.height(8.dp))
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        serviceTypes.forEach { type ->
                            val selected = filterType == type
                            Text(
                                text = type,
                                fontSize = 13.sp,
                                color = if (selected) AppColors.Primary else AppColors.TextPrimary,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(16.dp))
                                    .border(
                                        1.dp,
                                        if (selected) AppColors.Primary else AppColors.Divider,
                                        RoundedCornerShape(16.dp)
                                    )
                                    .clickable { filterType = type }
                                    .padding(horizontal = 16.dp, vertical = 8.dp)
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedButton(
                            onClick = { filterType = "全部" },
                            modifier = Modifier.weight(1f)
                        ) { Text("重置") }
                        Button(
                            onClick = { showFilter = false },
                            colors = ButtonDefaults.buttonColors(containerColor = AppColors.Primary),
                            modifier = Modifier.weight(1f)
                        ) { Text("确认") }
                    }
                }
                Divider(color = AppColors.Divider)
            }

            // Status tabs
            ScrollableTabRow(
                selectedTabIndex = statusTabs.indexOf(statusFilter).coerceAtLeast(0),
                containerColor = Color.White,
                contentColor = AppColors.TextPrimary,
                edgePadding = 16.dp
            ) {
                statusTabs.forEachIndexed { index, tab ->
                    Tab(
                        selected = statusFilter == tab,
                        onClick = { statusFilter = tab },
                        text = {
                            Text(tab, fontWeight = if (statusFilter == tab) FontWeight.Bold else FontWeight.Normal)
                        }
                    )
                }
            }

            LazyColumn(modifier = Modifier.fillMaxSize()) {
                // User-created orders first
                if (filteredUserOrders.isNotEmpty()) {
                    item {
                        Text("新订单", fontSize = 13.sp, color = AppColors.Primary,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.padding(16.dp, 8.dp))
                    }
                    items(filteredUserOrders) { order ->
                        OrderCard(
                            serviceType = order.serviceType,
                            vehicleType = order.vehicleType,
                            fromName = order.fromName,
                            toName = order.toName,
                            price = order.price,
                            status = order.status,
                            date = "刚刚",
                            onClick = { navController.navigate("order_detail/${order.id.toInt()}") }
                        )
                    }
                    item { Divider(thickness = 8.dp, color = AppColors.Surface) }
                }

                // Seed orders
                item {
                    Text("历史订单", fontSize = 13.sp, color = AppColors.TextSecondary,
                        modifier = Modifier.padding(16.dp, 8.dp))
                }
                items(filteredSeedOrders) { order ->
                    OrderCard(
                        serviceType = order.serviceType,
                        vehicleType = order.vehicleType,
                        fromName = order.fromName,
                        toName = order.toName,
                        price = order.price,
                        status = order.status,
                        date = order.date,
                        onClick = { navController.navigate("order_detail/${order.id}") }
                    )
                }
            }
        }
    }
}

@Composable
private fun OrderCard(
    serviceType: String, vehicleType: String,
    fromName: String, toName: String,
    price: Double, status: String, date: String,
    onClick: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(serviceType, fontSize = 13.sp, color = AppColors.TextSecondary)
            Text(" · ", color = AppColors.TextSecondary)
            Text(vehicleType, fontSize = 13.sp, color = AppColors.TextSecondary)
            Spacer(modifier = Modifier.weight(1f))
            Text(status, fontSize = 13.sp,
                color = if (status == "已完成") AppColors.Green else AppColors.Primary)
        }
        Spacer(modifier = Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(modifier = Modifier.size(6.dp).clip(RoundedCornerShape(3.dp)).background(AppColors.Green))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(fromName, fontSize = 14.sp, color = AppColors.TextPrimary, maxLines = 1)
                }
                Spacer(modifier = Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(modifier = Modifier.size(6.dp).clip(RoundedCornerShape(3.dp)).background(AppColors.Primary))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(toName, fontSize = 14.sp, color = AppColors.TextPrimary, maxLines = 1)
                }
            }
            Column(horizontalAlignment = Alignment.End) {
                Text("¥${String.format("%.1f", price)}", fontSize = 16.sp,
                    fontWeight = FontWeight.Bold, color = AppColors.TextPrimary)
                Text(date, fontSize = 11.sp, color = AppColors.TextSecondary)
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
        Divider(color = AppColors.Divider)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FlowRow(
    modifier: Modifier = Modifier,
    horizontalArrangement: Arrangement.Horizontal = Arrangement.Start,
    content: @Composable () -> Unit
) {
    androidx.compose.foundation.layout.FlowRow(
        modifier = modifier,
        horizontalArrangement = horizontalArrangement,
        content = { content() }
    )
}
