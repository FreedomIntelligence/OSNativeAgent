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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.phoneuse.mdidi.data.AppDatabase
import com.phoneuse.mdidi.data.SeedLoader
import com.phoneuse.mdidi.ui.theme.AppColors

@Composable
fun ProfileScreen(navController: NavController) {
    val context = LocalContext.current
    val coupons = remember { SeedLoader.getCoupons(context).filter { !it.isUsed } }
    val orders = remember { SeedLoader.getOrders(context) }
    val db = remember { AppDatabase(context) }
    var userOrders by remember { mutableStateOf(emptyList<AppDatabase.UserOrder>()) }
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) { userOrders = db.getUserOrders() }
    }
    val totalKm = remember {
        orders.sumOf { it.distance.removeSuffix("km").toDoubleOrNull() ?: 0.0 }
    }
    val totalTrips = remember(userOrders) { orders.size + userOrders.size }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .background(AppColors.Surface)
    ) {
        // Header
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(AppColors.ProfileHeaderBg)
                .padding(top = 40.dp, bottom = 16.dp, start = 16.dp, end = 16.dp)
        ) {
            Column {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Top
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(56.dp)
                                .clip(CircleShape)
                                .background(Color(0xFFFFB74D)),
                            contentAlignment = Alignment.Center
                        ) {
                            Text("\uD83D\uDE0A", fontSize = 28.sp)
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Column {
                            Text("出行小达人", fontSize = 18.sp, color = Color.White,
                                fontWeight = FontWeight.Bold)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("里程 ${String.format("%.0f", totalKm)} km · $totalTrips 次出行", fontSize = 12.sp, color = Color(0xFFBBBBBB))
                                Text(" | ", color = Color(0xFFBBBBBB))
                                Text(
                                    "更多成就 >",
                                    fontSize = 12.sp,
                                    color = Color(0xFFBBBBBB),
                                    modifier = Modifier.clickable {
                                        navController.navigate("travel_report")
                                    }
                                )
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        Icon(Icons.Filled.Chat, contentDescription = "消息",
                            tint = Color.White, modifier = Modifier.size(22.dp)
                                .clickable { navController.navigate("messages") })
                        Icon(Icons.Filled.Settings, contentDescription = "设置",
                            tint = Color.White, modifier = Modifier.size(22.dp)
                                .clickable { navController.navigate("settings") })
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                // VIP badge
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color(0xFF2A2A4A))
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("V1会员", fontSize = 13.sp, color = Color(0xFFFFD700), fontWeight = FontWeight.Bold)
                    Text(" | 免费领 骑行/包车/代驾券", fontSize = 12.sp, color = Color(0xFFBBBBBB))
                    Spacer(modifier = Modifier.weight(1f))
                    Text("会员中心 >", fontSize = 12.sp, color = Color(0xFFBBBBBB),
                        modifier = Modifier.clickable { navController.navigate("service_placeholder/会员中心") })
                }

                Spacer(modifier = Modifier.height(12.dp))

                // Promo banner
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFF3A2A1A))
                        .padding(12.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly
                ) {
                    listOf("打车立享\n6折" to "快车", "顺风车立减\n6元" to "顺风车", "打车免取消\n免" to "通用").forEach { (text, _) ->
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(text, fontSize = 12.sp, color = Color(0xFFFFD700), lineHeight = 16.sp)
                        }
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))
                Button(
                    onClick = { navController.navigate("coupons") },
                    modifier = Modifier.fillMaxWidth().height(40.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = AppColors.Primary),
                    shape = RoundedCornerShape(20.dp)
                ) {
                    Text("去使用", fontWeight = FontWeight.Bold)
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        // Quick entries row 1
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color.White)
                .padding(vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            ProfileEntry("全部订单", Icons.Filled.Receipt) { navController.navigate("order_list") }
            ProfileEntry("待出发", Icons.Filled.Schedule) { navController.navigate("order_list?filter=待出发") }
            ProfileEntry("待支付", Icons.Filled.Payment) { navController.navigate("order_list?filter=待支付") }
            ProfileEntry("开发票", Icons.Filled.Description) { navController.navigate("service_placeholder/开发票") }
            ProfileEntry("客服", Icons.Filled.Headphones) { navController.navigate("service_placeholder/客服") }
        }

        Spacer(modifier = Modifier.height(1.dp))

        // Quick entries row 2 - Assets
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color.White)
                .padding(vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            ProfileEntry("我的钱包", Icons.Filled.AccountBalanceWallet) { navController.navigate("wallet") }
            ProfileEntry("${coupons.size}张\n优惠卡券", Icons.Filled.CardGiftcard) { navController.navigate("coupons") }
            ProfileEntry("单单返现", Icons.Filled.MonetizationOn) { navController.navigate("service_placeholder/单单返现") }
            ProfileEntry("1个\n金融福利", Icons.Filled.Savings) { navController.navigate("service_placeholder/金融福利") }
            ProfileEntry("预估可借", Icons.Filled.CreditCard) { navController.navigate("service_placeholder/借钱") }
        }

        Spacer(modifier = Modifier.height(8.dp))

        // Services grid
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color.White)
                .padding(16.dp)
        ) {
            val serviceEntries = listOf(
                "成为司机" to "司机", "家庭账户" to "家庭", "企业权益" to "企业",
                "评价有奖" to "评价", "绿色出行" to "绿色", "滴滴支付" to "支付",
                "我的收藏" to "favorites", "地图反馈" to "地图", "公众评议" to "评议"
            )

            for (row in serviceEntries.chunked(3)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly
                ) {
                    row.forEach { (name, route) ->
                        Column(
                            modifier = Modifier
                                .width(80.dp)
                                .clickable {
                                    if (route == "favorites") navController.navigate("favorites")
                                    else navController.navigate("service_placeholder/$name")
                                }
                                .padding(vertical = 8.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Icon(
                                when (name) {
                                    "成为司机" -> Icons.Filled.DriveEta
                                    "家庭账户" -> Icons.Filled.People
                                    "企业权益" -> Icons.Filled.Business
                                    "评价有奖" -> Icons.Filled.Star
                                    "绿色出行" -> Icons.Filled.Eco
                                    "滴滴支付" -> Icons.Filled.Payment
                                    "我的收藏" -> Icons.Filled.Favorite
                                    "地图反馈" -> Icons.Filled.Map
                                    else -> Icons.Filled.Info
                                },
                                contentDescription = name,
                                modifier = Modifier.size(24.dp),
                                tint = AppColors.TextSecondary
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(name, fontSize = 12.sp, color = AppColors.TextPrimary)
                        }
                    }
                    repeat(3 - row.size) {
                        Spacer(modifier = Modifier.width(80.dp))
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        // Bottom entries
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color.White)
                .padding(16.dp)
        ) {
            val bottomEntries = listOf(
                "省钱套餐" to Icons.Filled.LocalOffer,
                "领车费" to Icons.Filled.Redeem,
                "学生专区" to Icons.Filled.School,
                "邀请赚钱" to Icons.Filled.Share,
                "福利群" to Icons.Filled.Group
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                bottomEntries.forEach { (name, icon) ->
                    Column(
                        modifier = Modifier
                            .clickable { navController.navigate("service_placeholder/$name") }
                            .padding(8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Icon(icon, contentDescription = name,
                            modifier = Modifier.size(28.dp), tint = AppColors.Primary)
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(name, fontSize = 11.sp, color = AppColors.TextPrimary)
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(80.dp))
    }
}

@Composable
private fun ProfileEntry(label: String, icon: androidx.compose.ui.graphics.vector.ImageVector, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .clickable(onClick = onClick)
            .padding(horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(icon, contentDescription = label,
            modifier = Modifier.size(24.dp), tint = AppColors.TextPrimary)
        Spacer(modifier = Modifier.height(4.dp))
        Text(label, fontSize = 11.sp, color = AppColors.TextPrimary,
            lineHeight = 14.sp, maxLines = 2)
    }
}
