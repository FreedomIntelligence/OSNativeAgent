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
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material3.Divider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import com.phoneuse.mqq.data.SeedLoader
import com.phoneuse.mqq.ui.theme.QQColors
import kotlinx.coroutines.launch

@Composable
fun MyProfileScreen(navController: NavController) {
    val context = LocalContext.current
    val currentUser = remember { SeedLoader.getCurrentUser(context) }
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
        ) {
            // Blue gradient header
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        brush = Brush.verticalGradient(
                            colors = listOf(
                                QQColors.Primary,
                                QQColors.PrimaryDark
                            )
                        )
                    )
                    .padding(top = 48.dp, bottom = 24.dp, start = 20.dp, end = 20.dp)
            ) {
                Column {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { navController.navigate("edit_profile") },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // Avatar emoji
                        Box(
                            modifier = Modifier
                                .size(64.dp)
                                .clip(CircleShape)
                                .background(Color.White.copy(alpha = 0.3f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = currentUser.avatarEmoji,
                                fontSize = 32.sp
                            )
                        }

                        Spacer(Modifier.width(16.dp))

                        Column(modifier = Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = currentUser.nickname,
                                    color = Color.White,
                                    fontSize = 22.sp,
                                    fontWeight = FontWeight.Bold
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = "切换账号",
                                    color = Color.White.copy(alpha = 0.7f),
                                    fontSize = 12.sp,
                                    modifier = Modifier.clickable {
                                        scope.launch {
                                            snackbarHostState.showSnackbar("切换账号功能开发中")
                                        }
                                    }
                                )
                            }
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = "QQ号: ${currentUser.qqNumber}",
                                color = Color.White.copy(alpha = 0.8f),
                                fontSize = 13.sp
                            )
                        }

                        // QR code icon
                        IconButton(onClick = {
                            scope.launch {
                                snackbarHostState.showSnackbar("二维码功能开发中")
                            }
                        }) {
                            Icon(
                                imageVector = Icons.Default.QrCode2,
                                contentDescription = "二维码",
                                tint = Color.White,
                                modifier = Modifier.size(24.dp)
                            )
                        }
                    }

                    Spacer(Modifier.height(16.dp))

                    // Signature with edit icon
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.clickable {
                            navController.navigate("signature_edit")
                        }
                    ) {
                        Text(
                            text = currentUser.signature,
                            color = Color.White.copy(alpha = 0.9f),
                            fontSize = 14.sp,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        Spacer(Modifier.width(6.dp))
                        Icon(
                            imageVector = Icons.Default.Edit,
                            contentDescription = "编辑个签",
                            tint = Color.White.copy(alpha = 0.7f),
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            }

            // Notification and thumbs up count
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color.White)
                    .padding(horizontal = 20.dp, vertical = 16.dp),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.clickable {
                        scope.launch {
                            snackbarHostState.showSnackbar("通知功能开发中")
                        }
                    }
                ) {
                    Text(
                        text = "12",
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        color = QQColors.TextPrimary
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "通知",
                        fontSize = 13.sp,
                        color = QQColors.TextSecondary
                    )
                }

                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.clickable {
                        scope.launch {
                            snackbarHostState.showSnackbar("赞功能开发中")
                        }
                    }
                ) {
                    Text(
                        text = "58",
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        color = QQColors.TextPrimary
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "\uD83D\uDC4D 赞",
                        fontSize = 13.sp,
                        color = QQColors.TextSecondary
                    )
                }
            }

            Spacer(Modifier.height(8.dp))

            // Menu items
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color.White)
            ) {
                ProfileMenuItem(
                    emoji = "\uD83D\uDCF7",
                    label = "相册",
                    onClick = {
                        scope.launch {
                            snackbarHostState.showSnackbar("相册功能开发中")
                        }
                    }
                )
                ProfileMenuDivider()
                ProfileMenuItem(
                    emoji = "\u2B50",
                    label = "收藏",
                    onClick = { navController.navigate("collections") }
                )
                ProfileMenuDivider()
                ProfileMenuItem(
                    emoji = "\uD83D\uDCC1",
                    label = "文件",
                    onClick = { navController.navigate("files") }
                )
                ProfileMenuDivider()
                ProfileMenuItem(
                    emoji = "\uD83D\uDCB0",
                    label = "钱包",
                    onClick = { navController.navigate("wallet") }
                )
                ProfileMenuDivider()
                ProfileMenuItem(
                    emoji = "\u2728",
                    label = "我的QQ空间",
                    onClick = { navController.navigate("qzone/0") }
                )
            }

            Spacer(Modifier.height(8.dp))

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color.White)
            ) {
                ProfileMenuItem(
                    emoji = "\uD83D\uDC51",
                    label = "会员中心",
                    onClick = {
                        scope.launch {
                            snackbarHostState.showSnackbar("会员中心开发中")
                        }
                    }
                )
                ProfileMenuDivider()
                ProfileMenuItem(
                    emoji = "\uD83C\uDFA8",
                    label = "个性装扮",
                    onClick = {
                        scope.launch {
                            snackbarHostState.showSnackbar("个性装扮开发中")
                        }
                    }
                )
                ProfileMenuDivider()
                ProfileMenuItem(
                    emoji = "\uD83D\uDCCA",
                    label = "我的活动",
                    onClick = {
                        scope.launch {
                            snackbarHostState.showSnackbar("我的活动开发中")
                        }
                    }
                )
                ProfileMenuDivider()
                ProfileMenuItem(
                    emoji = "\uD83D\uDD27",
                    label = "更多功能",
                    onClick = { navController.navigate("more_functions") }
                )
            }

            Spacer(Modifier.height(8.dp))

            // Bottom row: settings, night mode, cloud
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color.White)
                    .padding(vertical = 16.dp, horizontal = 20.dp),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.clickable {
                        navController.navigate("settings")
                    }
                ) {
                    Text(text = "\u2699\uFE0F", fontSize = 24.sp)
                    Spacer(Modifier.height(4.dp))
                    Text(text = "设置", fontSize = 12.sp, color = QQColors.TextSecondary)
                }

                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.clickable {
                        scope.launch {
                            snackbarHostState.showSnackbar("夜间模式开发中")
                        }
                    }
                ) {
                    Text(text = "\uD83C\uDF19", fontSize = 24.sp)
                    Spacer(Modifier.height(4.dp))
                    Text(text = "夜间", fontSize = 12.sp, color = QQColors.TextSecondary)
                }

                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.clickable {
                        scope.launch {
                            snackbarHostState.showSnackbar("云盘功能开发中")
                        }
                    }
                ) {
                    Text(text = "\u2601\uFE0F", fontSize = 24.sp)
                    Spacer(Modifier.height(4.dp))
                    Text(text = "云盘", fontSize = 12.sp, color = QQColors.TextSecondary)
                }
            }

            Spacer(Modifier.height(24.dp))
        }

        // Snackbar host
        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier.align(Alignment.BottomCenter)
        )
    }
}

@Composable
private fun ProfileMenuItem(
    emoji: String,
    label: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 15.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text = emoji, fontSize = 20.sp)
        Spacer(Modifier.width(14.dp))
        Text(
            text = label,
            fontSize = 16.sp,
            color = QQColors.TextPrimary
        )
        Spacer(Modifier.weight(1f))
        Icon(
            imageVector = Icons.Default.ChevronRight,
            contentDescription = null,
            tint = QQColors.TextSecondary,
            modifier = Modifier.size(20.dp)
        )
    }
}

@Composable
private fun ProfileMenuDivider() {
    Divider(
        color = QQColors.Divider,
        modifier = Modifier.padding(start = 54.dp)
    )
}
