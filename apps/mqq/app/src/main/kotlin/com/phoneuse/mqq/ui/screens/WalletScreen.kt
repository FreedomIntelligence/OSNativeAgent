package com.phoneuse.mqq.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountBalanceWallet
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.CreditCard
import androidx.compose.material.icons.filled.Diamond
import androidx.compose.material.icons.filled.Games
import androidx.compose.material.icons.filled.HomeRepairService
import androidx.compose.material.icons.filled.LocationCity
import androidx.compose.material.icons.filled.Redeem
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Divider
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import com.phoneuse.mqq.ui.theme.QQColors
import kotlinx.coroutines.launch

private data class WalletAction(
    val name: String,
    val icon: ImageVector,
    val color: Color
)

private val actionButtons = listOf(
    WalletAction("充值", Icons.Default.CreditCard, Color(0xFFFF9800)),
    WalletAction("提现", Icons.Default.AccountBalanceWallet, Color(0xFF4CAF50)),
    WalletAction("转账", Icons.Default.SwapHoriz, QQColors.Primary),
    WalletAction("红包", Icons.Default.Redeem, Color(0xFFFF5252))
)

private val serviceItems = listOf(
    WalletAction("QQ会员", Icons.Default.Diamond, Color(0xFFFF5252)),
    WalletAction("游戏充值", Icons.Default.Games, Color(0xFF7C4DFF)),
    WalletAction("生活缴费", Icons.Default.HomeRepairService, Color(0xFF00BCD4)),
    WalletAction("城市服务", Icons.Default.LocationCity, Color(0xFF3F51B5))
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WalletScreen(navController: NavController) {
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        "钱包",
                        fontWeight = FontWeight.Bold,
                        fontSize = 18.sp
                    )
                },
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "返回")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = QQColors.Background
                )
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .background(QQColors.Surface)
                .verticalScroll(rememberScrollState())
        ) {
            // Balance section
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                shape = RoundedCornerShape(12.dp),
                colors = CardDefaults.cardColors(containerColor = QQColors.Background),
                elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        "账户余额",
                        fontSize = 14.sp,
                        color = QQColors.TextSecondary
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(
                        verticalAlignment = Alignment.Bottom
                    ) {
                        Text(
                            "\u00A5",
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold,
                            color = QQColors.TextPrimary
                        )
                        Spacer(Modifier.width(2.dp))
                        Text(
                            "0.00",
                            fontSize = 36.sp,
                            fontWeight = FontWeight.Bold,
                            color = QQColors.TextPrimary
                        )
                    }
                }
            }

            // Action buttons row
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                shape = RoundedCornerShape(12.dp),
                colors = CardDefaults.cardColors(containerColor = QQColors.Background),
                elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 16.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly
                ) {
                    actionButtons.forEach { action ->
                        Column(
                            modifier = Modifier
                                .clickable {
                                    scope.launch {
                                        snackbarHostState.showSnackbar("${action.name}功能开发中")
                                    }
                                }
                                .padding(horizontal = 8.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(48.dp)
                                    .clip(CircleShape)
                                    .background(action.color.copy(alpha = 0.12f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    action.icon,
                                    contentDescription = action.name,
                                    tint = action.color,
                                    modifier = Modifier.size(24.dp)
                                )
                            }
                            Spacer(Modifier.height(8.dp))
                            Text(
                                action.name,
                                fontSize = 13.sp,
                                color = QQColors.TextPrimary
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(16.dp))

            // Service section
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                shape = RoundedCornerShape(12.dp),
                colors = CardDefaults.cardColors(containerColor = QQColors.Background),
                elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        "服务",
                        modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 8.dp),
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        color = QQColors.TextPrimary
                    )
                    serviceItems.forEachIndexed { index, service ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    scope.launch {
                                        snackbarHostState.showSnackbar("${service.name}功能开发中")
                                    }
                                }
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(40.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(service.color.copy(alpha = 0.12f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    service.icon,
                                    contentDescription = service.name,
                                    tint = service.color,
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                            Spacer(Modifier.width(14.dp))
                            Text(
                                service.name,
                                fontSize = 15.sp,
                                color = QQColors.TextPrimary,
                                modifier = Modifier.weight(1f)
                            )
                            Text(
                                ">",
                                fontSize = 16.sp,
                                color = QQColors.TextSecondary
                            )
                        }
                        if (index < serviceItems.lastIndex) {
                            Divider(
                                color = QQColors.Divider,
                                modifier = Modifier.padding(start = 70.dp, end = 16.dp)
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(24.dp))
        }
    }
}
