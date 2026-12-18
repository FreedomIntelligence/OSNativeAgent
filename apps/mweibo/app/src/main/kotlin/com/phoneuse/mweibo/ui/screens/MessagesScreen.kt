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
import android.widget.Toast
import com.phoneuse.mweibo.data.*
import com.phoneuse.mweibo.ui.theme.WeiboColors

@Composable
fun MessagesScreen(navController: NavController) {
    val context = LocalContext.current
    val version by WorldBus.version.collectAsState()
    val db = remember { WeiboDatabase(context) }
    val conversations = remember(version) { SeedLoader.load(context); db.currentConversations() }
    val users = remember { SeedLoader.getUsers(context) }
    val groups = remember { SeedLoader.getGroups(context) }
    val activities = remember { SeedLoader.getActivities(context) }
    val notifications = remember { SeedLoader.getNotifications(context) }
    var selectedTab by remember { mutableStateOf(2) }
    var selectedGroup by remember { mutableStateOf<WeiboGroup?>(null) }
    val topTabs = listOf("发现群", "动态", "消息")

    // Badge state from SharedPreferences
    val prefs = remember { context.getSharedPreferences("weibo_notifs", 0) }
    val readStates = remember { mutableStateMapOf<String, Boolean>() }
    LaunchedEffect(Unit) {
        listOf("mention", "comment", "like", "follow").forEach { type ->
            readStates[type] = prefs.getBoolean("read_$type", false)
        }
    }

    // Compute badge counts from seed data
    val badgeCounts = remember(readStates.toMap()) {
        mapOf(
            "mention" to if (readStates["mention"] == true) 0 else notifications.count { it.type == "mention" },
            "comment" to if (readStates["comment"] == true) 0 else notifications.count { it.type == "comment" },
            "like" to if (readStates["like"] == true) 0 else notifications.count { it.type == "like" },
            "follow" to if (readStates["follow"] == true) 0 else notifications.count { it.type == "follow" }
        )
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Top tabs
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            topTabs.forEachIndexed { index, tab ->
                Text(
                    text = tab,
                    fontSize = if (index == selectedTab) 18.sp else 16.sp,
                    fontWeight = if (index == selectedTab) FontWeight.Bold else FontWeight.Normal,
                    color = if (index == selectedTab) WeiboColors.TextPrimary else WeiboColors.TextSecondary,
                    modifier = Modifier.clickable { selectedTab = index }.padding(horizontal = 12.dp)
                )
            }
            Spacer(modifier = Modifier.weight(1f))
            IconButton(onClick = { navController.navigate("notification_settings") }) {
                Icon(Icons.Default.Settings, contentDescription = "消息设置")
            }
        }

        // Search bar
        OutlinedTextField(
            value = "",
            onValueChange = { },
            placeholder = { Text("搜索聊天记录、群号", fontSize = 14.sp) },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).height(44.dp),
            enabled = false,
            singleLine = true,
            leadingIcon = { Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(20.dp)) }
        )

        Spacer(modifier = Modifier.height(8.dp))

        when (selectedTab) {
            0 -> {
                // 发现群 - Groups list
                LazyColumn(modifier = Modifier.fillMaxSize()) {
                    items(groups) { group ->
                        Row(
                            modifier = Modifier.fillMaxWidth()
                                .clickable { selectedGroup = group }
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier.size(48.dp).clip(CircleShape).background(Color(0xFFE8EAF6)),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(group.name.take(1), fontSize = 18.sp, color = WeiboColors.Primary)
                            }
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(group.name, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Surface(
                                        color = Color(0xFFF5F5F5),
                                        shape = MaterialTheme.shapes.small
                                    ) {
                                        Text(
                                            group.category,
                                            fontSize = 11.sp,
                                            color = WeiboColors.TextSecondary,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                        )
                                    }
                                }
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(group.description, fontSize = 13.sp, color = WeiboColors.TextSecondary, maxLines = 1)
                                Spacer(modifier = Modifier.height(2.dp))
                                Text("${SeedLoader.formatCount(group.memberCount.toLong())}人已加入", fontSize = 12.sp,
                                    color = WeiboColors.TextSecondary)
                            }
                        }
                        Divider(color = WeiboColors.Divider)
                    }
                }
            }
            1 -> {
                // 动态 - Activities list
                LazyColumn(modifier = Modifier.fillMaxSize()) {
                    items(activities) { activity ->
                        val user = users.find { it.id == activity.userId }
                        Row(
                            modifier = Modifier.fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            Box(
                                modifier = Modifier.size(44.dp).clip(CircleShape).background(Color(0xFFE0E0E0)),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(user?.nickname?.take(1) ?: "?", fontSize = 16.sp)
                            }
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(user?.nickname ?: "用户", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(activity.type, fontSize = 12.sp, color = WeiboColors.TextSecondary)
                                }
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(activity.content, fontSize = 14.sp, maxLines = 3)
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(activity.createdAt, fontSize = 12.sp, color = WeiboColors.TextSecondary)
                            }
                        }
                        Divider(color = WeiboColors.Divider)
                    }
                }
            }
            2 -> {
                // 消息 - Notification categories + DM conversations
                LazyColumn(modifier = Modifier.fillMaxSize()) {
                    item {
                        MessageCategory(icon = Icons.Default.AlternateEmail, title = "@我的",
                            badge = badgeCounts["mention"] ?: 0,
                            onClick = {
                                prefs.edit().putBoolean("read_mention", true).apply()
                                readStates["mention"] = true
                                navController.navigate("notifications/mention")
                            })
                    }
                    item {
                        MessageCategory(icon = Icons.Default.ChatBubble, title = "评论",
                            badge = badgeCounts["comment"] ?: 0,
                            onClick = {
                                prefs.edit().putBoolean("read_comment", true).apply()
                                readStates["comment"] = true
                                navController.navigate("notifications/comment")
                            })
                    }
                    item {
                        MessageCategory(icon = Icons.Default.ThumbUp, title = "赞",
                            badge = badgeCounts["like"] ?: 0,
                            onClick = {
                                prefs.edit().putBoolean("read_like", true).apply()
                                readStates["like"] = true
                                navController.navigate("notifications/like")
                            })
                    }
                    item {
                        MessageCategory(icon = Icons.Default.PersonAdd, title = "新粉丝",
                            badge = badgeCounts["follow"] ?: 0,
                            onClick = {
                                prefs.edit().putBoolean("read_follow", true).apply()
                                readStates["follow"] = true
                                navController.navigate("notifications/follow")
                            })
                    }

                    item {
                        Divider(color = WeiboColors.Divider, thickness = 8.dp)
                    }

                    // DM conversations
                    items(conversations) { conv ->
                        val user = users.find { it.id == conv.userId }
                        val lastMsg = conv.messages.lastOrNull()
                        Row(
                            modifier = Modifier.fillMaxWidth()
                                .clickable { navController.navigate("dm/${conv.userId}") }
                                .padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(modifier = Modifier.size(48.dp).clip(CircleShape).background(Color(0xFFE0E0E0)),
                                contentAlignment = Alignment.Center) {
                                Text(user?.nickname?.take(1) ?: "?", fontSize = 18.sp)
                            }
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(user?.nickname ?: "用户", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                                Text(lastMsg?.content ?: "", fontSize = 14.sp, color = WeiboColors.TextSecondary,
                                    maxLines = 1)
                            }
                            Text(lastMsg?.createdAt?.takeLast(5) ?: "", fontSize = 12.sp, color = WeiboColors.TextSecondary)
                        }
                        Divider(color = WeiboColors.Divider)
                    }
                }
            }
        }
    }
    selectedGroup?.let { group ->
        AlertDialog(
            onDismissRequest = { selectedGroup = null },
            title = { Text(group.name) },
            text = { Text("${group.category} · ${SeedLoader.formatCount(group.memberCount.toLong())}人\n\n${group.description}\n\n群组目录仅供浏览，暂不提供群聊与入群。") },
            confirmButton = { TextButton(onClick = { selectedGroup = null }) { Text("关闭") } },
        )
    }
}

@Composable
fun MessageCategory(icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, badge: Int, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(modifier = Modifier.size(44.dp).clip(CircleShape).background(Color(0xFFF0F0F0)),
            contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription = title, tint = WeiboColors.Primary)
        }
        Spacer(modifier = Modifier.width(12.dp))
        Text(title, fontSize = 16.sp, modifier = Modifier.weight(1f))
        if (badge > 0) {
            Box(modifier = Modifier.size(20.dp).clip(CircleShape).background(WeiboColors.LikeRed),
                contentAlignment = Alignment.Center) {
                Text("$badge", color = Color.White, fontSize = 11.sp)
            }
        }
        Icon(Icons.Default.ChevronRight, contentDescription = null, tint = WeiboColors.TextSecondary)
    }
}
