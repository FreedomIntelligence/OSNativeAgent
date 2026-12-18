package com.phoneuse.mgaode.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController

private data class Badge(val name: String, val icon: ImageVector, val color: Color, val unlocked: Boolean, val desc: String)

private val badges = listOf(
    Badge("高德身份证", Icons.Default.Badge, Color(0xFF2D7CF6), true, "注册高德地图"),
    Badge("签到星人", Icons.Default.Stars, Color(0xFFFF6633), true, "连续签到7天"),
    Badge("探路先锋", Icons.Default.Explore, Color(0xFF4CAF50), false, "导航累计100公里"),
    Badge("美食达人", Icons.Default.Restaurant, Color(0xFFE53935), false, "收藏10家餐厅"),
    Badge("旅行家", Icons.Default.Flight, Color(0xFF9C27B0), false, "点亮5个城市"),
    Badge("公交达人", Icons.Default.DirectionsBus, Color(0xFF00B67A), false, "乘坐公交50次"),
    Badge("安全驾驶", Icons.Default.Shield, Color(0xFF2196F3), false, "安全导航30天"),
    Badge("社区贡献者", Icons.Default.Group, Color(0xFFFF9800), false, "发布5条评价"),
    Badge("夜行侠", Icons.Default.NightsStay, Color(0xFF673AB7), false, "夜间导航10次")
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AchievementsScreen(navController: NavController) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("成就勋章", fontWeight = FontWeight.Bold) },
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(Icons.Default.ArrowBack, "返回")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color(0xFF1A1A2E),
                    titleContentColor = Color.White,
                    navigationIconContentColor = Color.White
                )
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .background(Color(0xFF1A1A2E))
        ) {
            // Header
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("高德用户", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Color.White)
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    "获得 2 枚勋章 · 超过 15% 用户",
                    fontSize = 13.sp,
                    color = Color(0xFFAAAAAA)
                )
            }

            // Badge grid
            LazyVerticalGrid(
                columns = GridCells.Fixed(3),
                modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                items(badges) { badge ->
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.padding(4.dp)
                    ) {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = if (badge.unlocked) badge.color.copy(alpha = 0.2f) else Color(0xFF2A2A3E),
                            modifier = Modifier.size(72.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    badge.icon,
                                    contentDescription = badge.name,
                                    tint = if (badge.unlocked) badge.color else Color(0xFF555555),
                                    modifier = Modifier.size(36.dp)
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            badge.name,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            color = if (badge.unlocked) Color.White else Color(0xFF777777),
                            textAlign = TextAlign.Center,
                            maxLines = 1
                        )
                        Text(
                            if (badge.unlocked) "已获得" else badge.desc,
                            fontSize = 10.sp,
                            color = if (badge.unlocked) badge.color else Color(0xFF555555),
                            textAlign = TextAlign.Center,
                            maxLines = 1
                        )
                    }
                }
            }
        }
    }
}
