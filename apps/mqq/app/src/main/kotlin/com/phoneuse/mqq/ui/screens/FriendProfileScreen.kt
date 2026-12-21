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
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowForwardIos
import androidx.compose.material.icons.filled.Female
import androidx.compose.material.icons.filled.Male
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.ThumbUp
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Divider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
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
fun FriendProfileScreen(navController: NavController, contactId: Int) {
    val context = LocalContext.current
    val contact = remember { SeedLoader.getContact(context, contactId) }
    val conversations = remember { SeedLoader.getConversations(context) }
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    if (contact == null) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(16.dp)
        ) {
            IconButton(onClick = { navController.popBackStack() }) {
                Icon(Icons.Default.ArrowBack, contentDescription = "返回")
            }
            Text("用户未找到", modifier = Modifier.padding(16.dp))
        }
        return
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
        ) {
            // Blue gradient top area
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(220.dp)
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(QQColors.PrimaryDark, QQColors.Primary)
                        )
                    )
            ) {
                // Top bar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "返回", tint = Color.White)
                    }
                    IconButton(onClick = {
                        scope.launch { snackbarHostState.showSnackbar("更多选项") }
                    }) {
                        Icon(Icons.Default.MoreVert, contentDescription = "更多", tint = Color.White)
                    }
                }

                // Avatar with online status badge
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .offset(y = 40.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Box {
                        Box(
                            modifier = Modifier
                                .size(80.dp)
                                .clip(CircleShape)
                                .background(Color.White),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(contact.avatarEmoji, fontSize = 40.sp)
                        }
                        if (contact.onlineStatus == "在线") {
                            Box(
                                modifier = Modifier
                                    .size(16.dp)
                                    .clip(CircleShape)
                                    .background(QQColors.OnlineGreen)
                                    .align(Alignment.BottomEnd)
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(48.dp))

            // Name
            Text(
                contact.nickname,
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
                color = QQColors.TextPrimary,
                modifier = Modifier.align(Alignment.CenterHorizontally)
            )

            // Nickname label
            Text(
                "昵称: ${contact.nickname}",
                fontSize = 13.sp,
                color = QQColors.TextSecondary,
                modifier = Modifier
                    .align(Alignment.CenterHorizontally)
                    .padding(top = 4.dp)
            )

            Spacer(Modifier.height(8.dp))

            // QQ号
            Text(
                "QQ号: ${contact.qqNumber}",
                fontSize = 14.sp,
                color = QQColors.TextSecondary,
                modifier = Modifier.align(Alignment.CenterHorizontally)
            )

            Spacer(Modifier.height(8.dp))

            // Likes count
            Row(
                modifier = Modifier.align(Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Icons.Default.ThumbUp,
                    contentDescription = "赞",
                    tint = QQColors.Primary,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    "6566",
                    fontSize = 14.sp,
                    color = QQColors.Primary,
                    fontWeight = FontWeight.Medium
                )
            }

            Spacer(Modifier.height(12.dp))

            // Info row: gender + age + constellation + location
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 32.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    if (contact.gender == "男") Icons.Default.Male else Icons.Default.Female,
                    contentDescription = contact.gender,
                    tint = if (contact.gender == "男") QQColors.Primary else Color(0xFFFF69B4),
                    modifier = Modifier.size(16.dp)
                )
                Spacer(Modifier.width(4.dp))
                Text("${contact.age}岁", fontSize = 13.sp, color = QQColors.TextSecondary)
                Spacer(Modifier.width(12.dp))
                Text("|", fontSize = 13.sp, color = QQColors.Divider)
                Spacer(Modifier.width(12.dp))
                Text(contact.constellation, fontSize = 13.sp, color = QQColors.TextSecondary)
                Spacer(Modifier.width(12.dp))
                Text("|", fontSize = 13.sp, color = QQColors.Divider)
                Spacer(Modifier.width(12.dp))
                Text(contact.location, fontSize = 13.sp, color = QQColors.TextSecondary)
            }

            Spacer(Modifier.height(12.dp))

            // Level + VIP badges
            Row(
                modifier = Modifier.align(Alignment.CenterHorizontally),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .background(
                            color = when {
                                contact.level >= 600 -> Color(0xFFFFD700)
                                contact.level >= 400 -> QQColors.Primary
                                else -> QQColors.TextSecondary
                            },
                            shape = RoundedCornerShape(4.dp)
                        )
                        .padding(horizontal = 8.dp, vertical = 2.dp)
                ) {
                    Text(
                        "LV${contact.level}",
                        fontSize = 11.sp,
                        color = Color.White,
                        fontWeight = FontWeight.Bold
                    )
                }
                Box(
                    modifier = Modifier
                        .background(Color(0xFFFF4500), RoundedCornerShape(4.dp))
                        .padding(horizontal = 8.dp, vertical = 2.dp)
                ) {
                    Text(
                        "VIP",
                        fontSize = 11.sp,
                        color = Color.White,
                        fontWeight = FontWeight.Bold
                    )
                }
            }

            Spacer(Modifier.height(12.dp))

            // Signature
            if (contact.signature.isNotBlank()) {
                Text(
                    contact.signature,
                    fontSize = 14.sp,
                    color = QQColors.TextSecondary,
                    modifier = Modifier
                        .align(Alignment.CenterHorizontally)
                        .padding(horizontal = 32.dp)
                )
            }

            Spacer(Modifier.height(20.dp))
            Divider(color = QQColors.Divider, thickness = 8.dp)

            // "他的QQ空间"
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color.White)
                    .clickable { navController.navigate("qzone/$contactId") }
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "他的QQ空间",
                    fontSize = 16.sp,
                    color = QQColors.TextPrimary,
                    modifier = Modifier.weight(1f)
                )
                Icon(
                    Icons.Default.ArrowForwardIos,
                    contentDescription = null,
                    tint = QQColors.TextSecondary,
                    modifier = Modifier.size(14.dp)
                )
            }

            Divider(color = QQColors.Divider, modifier = Modifier.padding(start = 16.dp))

            // "向好友匿名提问"
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color.White)
                    .clickable {
                        scope.launch { snackbarHostState.showSnackbar("向好友匿名提问") }
                    }
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "向好友匿名提问",
                    fontSize = 16.sp,
                    color = QQColors.TextPrimary,
                    modifier = Modifier.weight(1f)
                )
                Icon(
                    Icons.Default.ArrowForwardIos,
                    contentDescription = null,
                    tint = QQColors.TextSecondary,
                    modifier = Modifier.size(14.dp)
                )
            }

            Divider(color = QQColors.Divider, thickness = 8.dp)

            Spacer(Modifier.height(24.dp))

            // Bottom action buttons
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedButton(
                    onClick = {
                        scope.launch { snackbarHostState.showSnackbar("音视频通话功能") }
                    },
                    shape = RoundedCornerShape(24.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(44.dp)
                ) {
                    Text("音视频通话", fontSize = 14.sp, color = QQColors.TextPrimary)
                }

                OutlinedButton(
                    onClick = {
                        scope.launch { snackbarHostState.showSnackbar("送礼物功能") }
                    },
                    shape = RoundedCornerShape(24.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(44.dp)
                ) {
                    Text("送礼物", fontSize = 14.sp, color = QQColors.TextPrimary)
                }
            }

            Spacer(Modifier.height(12.dp))

            // "发消息" button
            Button(
                onClick = {
                    val conv = conversations.find { it.contactId == contactId }
                    if (conv != null) {
                        navController.navigate("chat/${conv.id}")
                    } else {
                        navController.navigate("chat_new/$contactId")
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = QQColors.Primary),
                shape = RoundedCornerShape(24.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp)
                    .padding(horizontal = 24.dp)
            ) {
                Text("发消息", fontSize = 16.sp, color = Color.White, fontWeight = FontWeight.Medium)
            }

            Spacer(Modifier.height(32.dp))
        }
    }
}
