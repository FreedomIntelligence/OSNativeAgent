package com.phoneuse.mweibo.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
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
import com.phoneuse.mweibo.data.SeedLoader
import com.phoneuse.mweibo.ui.theme.WeiboColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NotificationsDetailScreen(navController: NavController, type: String) {
    val context = LocalContext.current
    val notifications = remember { SeedLoader.getNotificationsByType(context, type) }
    val users = remember { SeedLoader.getUsers(context) }

    val title = when (type) {
        "like" -> "赞"
        "comment" -> "评论"
        "mention" -> "@我的"
        "follow" -> "新粉丝"
        else -> "通知"
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title) },
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "返回")
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(modifier = Modifier.fillMaxSize().padding(padding)) {
            items(notifications) { notification ->
                val fromUser = users.find { it.id == notification.fromUserId }
                Row(
                    modifier = Modifier.fillMaxWidth()
                        .clickable { fromUser?.let { navController.navigate("user/${it.id}") } }
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(modifier = Modifier.size(44.dp).clip(CircleShape).background(Color(0xFFE0E0E0)),
                        contentAlignment = Alignment.Center) {
                        Text(fromUser?.nickname?.take(1) ?: "?", fontSize = 16.sp)
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(fromUser?.nickname ?: "用户", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                            if (fromUser?.isVerified == true) {
                                Spacer(modifier = Modifier.width(4.dp))
                                Icon(Icons.Default.Verified, contentDescription = "V",
                                    tint = WeiboColors.VerifiedOrange, modifier = Modifier.size(14.dp))
                            }
                        }
                        Text(notification.content, fontSize = 14.sp, color = WeiboColors.TextSecondary)
                        Text(notification.createdAt, fontSize = 12.sp, color = WeiboColors.TextSecondary)
                    }
                }
                Divider(color = WeiboColors.Divider)
            }

            if (notifications.isEmpty()) {
                item {
                    Box(modifier = Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                        Text("暂无通知", color = WeiboColors.TextSecondary)
                    }
                }
            }
        }
    }
}
