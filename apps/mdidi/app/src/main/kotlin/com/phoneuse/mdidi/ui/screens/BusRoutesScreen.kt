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
import com.phoneuse.mdidi.data.SeedLoader
import com.phoneuse.mdidi.ui.theme.AppColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BusRoutesScreen(navController: NavController) {
    val context = LocalContext.current
    val busRoutes = remember { SeedLoader.getBusRoutes(context) }
    var selectedTab by remember { mutableStateOf(0) }
    val tabs = listOf("热点路线", "旅游热线")

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                title = { Text("站点巴士") },
                actions = {
                    TextButton(onClick = { navController.navigate("order_list") }) {
                        Text("全部订单", color = AppColors.TextPrimary)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.White)
            )
        }
    ) { padding ->
        Column(modifier = Modifier.padding(padding).fillMaxSize()) {
            // Route selector
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(AppColors.Primary.copy(alpha = 0.1f))
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("北京市", fontSize = 14.sp, fontWeight = FontWeight.Medium)
                    Text("任意站点", fontSize = 12.sp, color = AppColors.TextSecondary)
                }
                Icon(Icons.Filled.SwapHoriz, contentDescription = null,
                    tint = AppColors.Primary, modifier = Modifier.size(24.dp))
                Column(modifier = Modifier.weight(1f), horizontalAlignment = Alignment.End) {
                    Text("选择目的地", fontSize = 14.sp, color = AppColors.Primary)
                    Text("请选择下车站点", fontSize = 12.sp, color = AppColors.TextSecondary)
                }
            }

            // Search button
            Button(
                onClick = { navController.navigate("service_placeholder/查看班次") },
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                colors = ButtonDefaults.buttonColors(containerColor = AppColors.Primary),
                shape = RoundedCornerShape(24.dp)
            ) {
                Text("查看班次", fontSize = 16.sp, fontWeight = FontWeight.Bold)
            }

            // Tabs
            Row(modifier = Modifier.padding(horizontal = 16.dp)) {
                tabs.forEachIndexed { index, tab ->
                    Text(
                        tab, fontSize = 14.sp,
                        fontWeight = if (selectedTab == index) FontWeight.Bold else FontWeight.Normal,
                        color = if (selectedTab == index) AppColors.Primary else AppColors.TextSecondary,
                        modifier = Modifier
                            .clickable { selectedTab = index }
                            .padding(end = 16.dp, bottom = 8.dp)
                    )
                }
            }

            Divider(color = AppColors.Divider)

            // Route list
            LazyColumn {
                items(busRoutes) { route ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { navController.navigate("service_placeholder/${route.fromCity}-${route.toCity}") }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("${route.fromCity} - ${route.toCity}", fontSize = 15.sp,
                                fontWeight = FontWeight.Medium)
                            Text(route.schedule, fontSize = 12.sp, color = AppColors.TextSecondary)
                        }
                        Text("${route.price.toInt()}元起", fontSize = 16.sp,
                            color = AppColors.Red, fontWeight = FontWeight.Bold)
                    }
                    Divider(color = AppColors.Divider, modifier = Modifier.padding(start = 16.dp))
                }
            }
        }
    }
}
