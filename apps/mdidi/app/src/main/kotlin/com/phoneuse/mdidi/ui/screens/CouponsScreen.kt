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
fun CouponsScreen(navController: NavController) {
    val context = LocalContext.current
    val allCoupons = remember { SeedLoader.getCoupons(context) }
    var selectedTab by remember { mutableStateOf(0) }
    val tabs = listOf("全部", "快车", "专车", "拼车", "其他")

    val filteredCoupons = remember(selectedTab) {
        when (selectedTab) {
            0 -> allCoupons.filter { !it.isUsed }
            1 -> allCoupons.filter { !it.isUsed && it.serviceType.contains("快") }
            2 -> allCoupons.filter { !it.isUsed && it.serviceType.contains("专") }
            3 -> allCoupons.filter { !it.isUsed && it.serviceType.contains("拼") }
            else -> allCoupons.filter { !it.isUsed && !it.serviceType.contains("快") && !it.serviceType.contains("专") && !it.serviceType.contains("拼") }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("优惠券", fontWeight = FontWeight.Medium) },
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.White)
            )
        }
    ) { padding ->
        Column(modifier = Modifier.padding(padding)) {
            // Tab row
            ScrollableTabRow(
                selectedTabIndex = selectedTab,
                containerColor = Color.White,
                contentColor = AppColors.TextPrimary,
                edgePadding = 8.dp,
                indicator = {},
                divider = {}
            ) {
                tabs.forEachIndexed { index, tab ->
                    Tab(
                        selected = selectedTab == index,
                        onClick = { selectedTab = index },
                        text = {
                            Text(tab, fontSize = 14.sp,
                                fontWeight = if (selectedTab == index) FontWeight.Bold else FontWeight.Normal,
                                color = if (selectedTab == index) AppColors.Primary else AppColors.TextSecondary)
                        }
                    )
                }
            }
            Divider(color = AppColors.Divider)

            // Summary
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(AppColors.TagBg)
                    .padding(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("可用 ", fontSize = 14.sp, color = AppColors.TextPrimary)
                Text("${filteredCoupons.size}", fontSize = 18.sp, color = AppColors.Primary,
                    fontWeight = FontWeight.Bold)
                Text(" 张", fontSize = 14.sp, color = AppColors.TextPrimary)
            }

            // Coupon list
            LazyColumn(modifier = Modifier.fillMaxSize()) {
                items(filteredCoupons) { coupon ->
                    CouponCard(
                        title = coupon.title,
                        amount = coupon.amount,
                        minPrice = coupon.minPrice,
                        serviceType = coupon.serviceType,
                        expireDate = coupon.expireDate,
                        onUse = { navController.navigate("location_search/to") }
                    )
                }
                if (filteredCoupons.isEmpty()) {
                    item {
                        Box(
                            modifier = Modifier.fillMaxWidth().padding(32.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text("暂无该类型优惠券", color = AppColors.TextSecondary)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CouponCard(
    title: String, amount: Double, minPrice: Double,
    serviceType: String, expireDate: String, onUse: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .clip(RoundedCornerShape(8.dp))
            .border(1.dp, AppColors.Divider, RoundedCornerShape(8.dp))
            .background(Color.White),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Left: amount
        Box(
            modifier = Modifier
                .width(80.dp)
                .fillMaxHeight()
                .background(AppColors.Primary)
                .padding(12.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                if (amount > 0) {
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text("¥", fontSize = 14.sp, color = Color.White)
                        Text("${amount.toInt()}", fontSize = 24.sp, color = Color.White,
                            fontWeight = FontWeight.Bold)
                    }
                } else {
                    Text("5折", fontSize = 22.sp, color = Color.White, fontWeight = FontWeight.Bold)
                }
            }
        }

        // Right: info
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(12.dp)
        ) {
            Text(title, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = AppColors.TextPrimary)
            Spacer(modifier = Modifier.height(4.dp))
            if (minPrice > 0) {
                Text("满${minPrice.toInt()}元可用", fontSize = 12.sp, color = AppColors.TextSecondary)
            }
            Text("适用: $serviceType", fontSize = 12.sp, color = AppColors.TextSecondary)
            Text("有效期至 $expireDate", fontSize = 11.sp, color = AppColors.TextSecondary)
        }

        // Use button
        Text(
            "去使用",
            fontSize = 13.sp,
            color = AppColors.Primary,
            fontWeight = FontWeight.Medium,
            modifier = Modifier
                .clip(RoundedCornerShape(16.dp))
                .border(1.dp, AppColors.Primary, RoundedCornerShape(16.dp))
                .clickable(onClick = onUse)
                .padding(horizontal = 12.dp, vertical = 6.dp)
        )
        Spacer(modifier = Modifier.width(12.dp))
    }
}
