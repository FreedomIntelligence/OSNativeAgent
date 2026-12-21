package com.phoneuse.mdidi.ui.screens

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import androidx.compose.ui.platform.LocalContext
import com.phoneuse.mdidi.data.SeedLoader
import com.phoneuse.mdidi.ui.theme.AppColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TravelReportScreen(navController: NavController) {
    val context = LocalContext.current
    val orders = remember { SeedLoader.getOrders(context) }
    val totalKm = remember { orders.sumOf { it.distance.removeSuffix("km").toDoubleOrNull() ?: 0.0 } }
    val totalSpent = remember { orders.sumOf { it.price } }
    val citiesVisited = remember { orders.flatMap { listOf(it.fromName, it.toName) }.distinct().size }
    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                title = {},
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color(0xFFFDE8D0))
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .background(Color(0xFFFDE8D0))
        ) {
            // Header
            Column(modifier = Modifier.padding(16.dp)) {
                Text("滴滴", fontSize = 14.sp, color = AppColors.Primary)
                Text("出行报告", fontSize = 32.sp, fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.height(8.dp))
                Text("2026.01.01 - 2026.04.10", fontSize = 14.sp, color = AppColors.TextSecondary)
            }

            // Stats cards
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.White)
                    .padding(16.dp)
            ) {
                Row(modifier = Modifier.fillMaxWidth()) {
                    // Tab: week/month
                    var timeTab by remember { mutableStateOf(0) }
                    listOf("周", "月").forEachIndexed { i, label ->
                        Text(
                            label, fontSize = 14.sp,
                            color = if (timeTab == i) Color.White else AppColors.TextPrimary,
                            modifier = Modifier
                                .clip(RoundedCornerShape(16.dp))
                                .background(if (timeTab == i) AppColors.TextPrimary else AppColors.Surface)
                                .clickable { timeTab = i }
                                .padding(horizontal = 16.dp, vertical = 6.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly
                ) {
                    StatItem("累计出行", String.format("%.0f", totalKm), "公里")
                    StatItem("出行消费", String.format("%.1f", totalSpent), "元")
                    StatItem("已省", "42.3", "元")
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            // Achievements
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.White)
                        .padding(16.dp)
                ) {
                    Column {
                        Text("\uD83D\uDE97", fontSize = 32.sp)
                        Text("${String.format("%.0f", totalKm)}km", fontSize = 24.sp, fontWeight = FontWeight.Bold)
                        Text("里程记录 >", fontSize = 13.sp, color = AppColors.TextSecondary,
                            modifier = Modifier.clickable { navController.navigate("service_placeholder/里程记录") })
                    }
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.White)
                        .padding(16.dp)
                ) {
                    Column {
                        Text("\uD83C\uDFD9", fontSize = 32.sp)
                        Text("${citiesVisited}个", fontSize = 24.sp, fontWeight = FontWeight.Bold)
                        Text("城市解锁 >", fontSize = 13.sp, color = AppColors.TextSecondary,
                            modifier = Modifier.clickable { navController.navigate("service_placeholder/城市解锁") })
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // Badges
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.White)
                    .padding(16.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("\uD83C\uDFC5", fontSize = 28.sp)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("0枚", fontSize = 20.sp, fontWeight = FontWeight.Bold)
                    Spacer(modifier = Modifier.weight(1f))
                    Text("成就徽章 >", fontSize = 13.sp, color = AppColors.TextSecondary,
                        modifier = Modifier.clickable { navController.navigate("service_placeholder/成就徽章") })
                }
            }

            Spacer(modifier = Modifier.height(32.dp))
        }
    }
}

@Composable
private fun StatItem(label: String, value: String, unit: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, fontSize = 12.sp, color = AppColors.TextSecondary)
        Spacer(modifier = Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.Bottom) {
            Text(value, fontSize = 22.sp, fontWeight = FontWeight.Bold, color = AppColors.TextPrimary)
            Text(unit, fontSize = 12.sp, color = AppColors.TextSecondary)
        }
    }
}
