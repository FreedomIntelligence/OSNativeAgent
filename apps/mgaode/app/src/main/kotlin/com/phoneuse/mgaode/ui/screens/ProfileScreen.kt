package com.phoneuse.mgaode.ui.screens

import android.widget.Toast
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import com.phoneuse.mgaode.data.GaodeDatabase

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProfileScreen(navController: NavController) {
    val context = LocalContext.current
    val db = remember { GaodeDatabase(context) }
    val favCount = remember { db.getFavorites().size }
    val reviewCount = remember { db.getMyReviews().size }
    val historyCount = remember { db.getBrowseHistoryCount() }

    Scaffold { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .background(Color(0xFFF5F5F5))
                .verticalScroll(rememberScrollState())
        ) {
            // Profile header
            Surface(color = Color.White) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    // Avatar
                    Surface(
                        shape = CircleShape,
                        color = Color(0xFF2D7CF6),
                        modifier = Modifier.size(64.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(Icons.Default.Person, null, tint = Color.White, modifier = Modifier.size(36.dp))
                        }
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Text("高德用户", fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    Text("高德号: GD20260410", fontSize = 12.sp, color = Color(0xFF999999))

                    Spacer(modifier = Modifier.height(12.dp))

                    // Stats row - navigate to follows screen
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly
                    ) {
                        StatItem("关注", "12", onClick = { navController.navigate("follows?tab=0") })
                        StatItem("粉丝", "3", onClick = { navController.navigate("follows?tab=1") })
                        StatItem("获赞", "0", onClick = { navController.navigate("my_reviews") })
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            // 足迹 section (like real app)
            Surface(
                color = Color.Transparent,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 0.dp)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(120.dp)
                        .background(
                            Brush.horizontalGradient(
                                colors = listOf(Color(0xFF1B6FD1), Color(0xFF43A5F5))
                            )
                        )
                        .clickable {
                            Toast.makeText(context, "足迹功能", Toast.LENGTH_SHORT).show()
                        }
                        .padding(20.dp)
                ) {
                    Column {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.NearMe, null, tint = Color.White, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("足迹", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(verticalAlignment = Alignment.Bottom) {
                            Text("1280", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 28.sp)
                            Text("公里", color = Color.White.copy(alpha = 0.8f), fontSize = 13.sp, modifier = Modifier.padding(start = 4.dp, bottom = 4.dp))
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(24.dp)
                        ) {
                            Column {
                                Text("点亮城市 >", color = Color.White.copy(alpha = 0.7f), fontSize = 11.sp)
                                Text("3", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                            }
                            Column {
                                Text("走过西安 >", color = Color.White.copy(alpha = 0.7f), fontSize = 11.sp)
                                Text("68.5%", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                            }
                            Column {
                                Text("打卡点", color = Color.White.copy(alpha = 0.7f), fontSize = 11.sp)
                                Text("15", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            // Achievement section - clickable
            Surface(
                color = Color.White,
                modifier = Modifier.clickable { navController.navigate("achievements") }
            ) {
                Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("成就勋章", fontWeight = FontWeight.Medium, fontSize = 15.sp)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("已收集2枚", fontSize = 12.sp, color = Color(0xFF999999))
                            Icon(Icons.Default.ChevronRight, null, tint = Color(0xFFCCCCCC), modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            // Icon row (订单/收藏/待评价/我的店铺/钱包卡券) like real app
            Surface(color = Color.White) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 16.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly
                ) {
                    ProfileIconItem(Icons.Default.Receipt, "订单") {
                        Toast.makeText(context, "暂无订单", Toast.LENGTH_SHORT).show()
                    }
                    ProfileIconItem(Icons.Default.StarBorder, "收藏") {
                        navController.navigate("favorites")
                    }
                    ProfileIconItem(Icons.Default.RateReview, "待评价") {
                        navController.navigate("my_reviews")
                    }
                    ProfileIconItem(Icons.Default.Store, "我的店铺") {
                        Toast.makeText(context, "暂无店铺信息", Toast.LENGTH_SHORT).show()
                    }
                    ProfileIconItem(Icons.Default.AccountBalanceWallet, "钱包卡券") {
                        Toast.makeText(context, "暂无可用卡券", Toast.LENGTH_SHORT).show()
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            // My data section
            Surface(color = Color.White) {
                Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly
                    ) {
                        ProfileStatCard("评价", "$reviewCount", onClick = { navController.navigate("my_reviews") })
                        ProfileStatCard("收藏", "$favCount", onClick = { navController.navigate("favorites") })
                        ProfileStatCard("足迹", "$historyCount", onClick = { navController.navigate("browse_history") })
                        ProfileStatCard("消息", "12", onClick = { navController.navigate("messages") })
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            // Menu items
            Surface(color = Color.White) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    ProfileMenuItem(Icons.Default.Star, "我的收藏", "$favCount") { navController.navigate("favorites") }
                    ProfileMenuItem(Icons.Default.RateReview, "我的评价", "$reviewCount") { navController.navigate("my_reviews") }
                    ProfileMenuItem(Icons.Default.History, "历史记录", "$historyCount") { navController.navigate("browse_history") }
                    ProfileMenuItem(Icons.Default.Notifications, "消息通知", "3") { navController.navigate("messages") }
                    ProfileMenuItem(Icons.Default.Hotel, "酒店订单", "") { navController.navigate("hotel_list") }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            Surface(color = Color.White) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    ProfileMenuItem(Icons.Default.DirectionsCar, "车主服务", "") {
                        Toast.makeText(context, "车主服务暂未开放", Toast.LENGTH_SHORT).show()
                    }
                    ProfileMenuItem(Icons.Default.CardGiftcard, "我的卡券", "") {
                        Toast.makeText(context, "暂无可用卡券", Toast.LENGTH_SHORT).show()
                    }
                    ProfileMenuItem(Icons.Default.Settings, "设置", "") { navController.navigate("settings") }
                    ProfileMenuItem(Icons.Default.Help, "帮助中心", "") {
                        Toast.makeText(context, "客服热线: 400-810-0080", Toast.LENGTH_SHORT).show()
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

@Composable
private fun StatItem(label: String, count: String, onClick: () -> Unit) {
    Column(
        modifier = Modifier.clickable(onClick = onClick).padding(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(count, fontSize = 18.sp, fontWeight = FontWeight.Bold)
        Text(label, fontSize = 12.sp, color = Color(0xFF999999))
    }
}

@Composable
private fun ProfileIconItem(icon: ImageVector, label: String, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .clickable(onClick = onClick)
            .padding(horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(icon, contentDescription = label, tint = Color(0xFF333333), modifier = Modifier.size(26.dp))
        Spacer(modifier = Modifier.height(6.dp))
        Text(label, fontSize = 11.sp, color = Color(0xFF333333))
    }
}

@Composable
private fun ProfileStatCard(label: String, count: String, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .clickable(onClick = onClick)
            .padding(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(count, fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Color(0xFF2D7CF6))
        Text("$label >", fontSize = 12.sp, color = Color(0xFF999999))
    }
}

@Composable
private fun ProfileMenuItem(icon: ImageVector, title: String, badge: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, title, tint = Color(0xFF666666), modifier = Modifier.size(22.dp))
        Spacer(modifier = Modifier.width(12.dp))
        Text(title, fontSize = 15.sp, modifier = Modifier.weight(1f))
        if (badge.isNotEmpty()) {
            Text(badge, fontSize = 13.sp, color = Color(0xFF999999))
            Spacer(modifier = Modifier.width(4.dp))
        }
        Icon(Icons.Default.ChevronRight, null, tint = Color(0xFFCCCCCC), modifier = Modifier.size(20.dp))
    }
    Divider(modifier = Modifier.padding(start = 50.dp))
}
