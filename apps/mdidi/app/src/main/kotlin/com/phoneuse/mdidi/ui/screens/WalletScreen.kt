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
import com.phoneuse.mdidi.ui.theme.AppColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WalletScreen(navController: NavController) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("我的钱包") },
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
            modifier = Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState())
        ) {
            // Balance card
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(AppColors.Primary)
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("账户余额", fontSize = 14.sp, color = Color.White.copy(alpha = 0.8f))
                Spacer(modifier = Modifier.height(8.dp))
                Text("¥0.00", fontSize = 36.sp, fontWeight = FontWeight.Bold, color = Color.White)
                Spacer(modifier = Modifier.height(16.dp))
                Button(
                    onClick = { navController.navigate("service_placeholder/充值") },
                    colors = ButtonDefaults.buttonColors(containerColor = Color.White),
                    shape = RoundedCornerShape(20.dp)
                ) {
                    Text("充值", color = AppColors.Primary, fontWeight = FontWeight.Bold)
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            // Entries
            val entries = listOf(
                "支付方式" to Icons.Filled.Payment,
                "银行卡" to Icons.Filled.CreditCard,
                "交易记录" to Icons.Filled.Receipt,
                "滴滴支付" to Icons.Filled.AccountBalance,
                "免密支付设置" to Icons.Filled.Lock,
                "发票管理" to Icons.Filled.Description
            )

            Column(modifier = Modifier.fillMaxWidth().background(Color.White)) {
                entries.forEachIndexed { index, (name, icon) ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { navController.navigate("service_placeholder/$name") }
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(icon, contentDescription = null, modifier = Modifier.size(22.dp),
                            tint = AppColors.TextPrimary)
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(name, fontSize = 15.sp, modifier = Modifier.weight(1f))
                        Icon(Icons.Filled.ChevronRight, contentDescription = null,
                            tint = AppColors.TextSecondary, modifier = Modifier.size(20.dp))
                    }
                    if (index < entries.size - 1) {
                        Divider(color = AppColors.Divider, modifier = Modifier.padding(start = 50.dp))
                    }
                }
            }
        }
    }
}
