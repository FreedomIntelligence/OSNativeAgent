package com.phoneuse.mweibo.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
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
import com.phoneuse.mweibo.data.*
import com.phoneuse.mweibo.ui.theme.WeiboColors

@Composable
fun DiscoverScreen(navController: NavController) {
    val context = LocalContext.current
    // DMW C2 adaptation (see ADAPTATION.md): re-read the database when the world
    // changes (RESET/INJECT bumps WorldBus).
    val worldVersion by WorldBus.version.collectAsState()
    val hotSearches = remember(worldVersion) { SeedLoader.getHotSearches(context) }
    val hotQuestions = remember(worldVersion) { SeedLoader.getHotQuestions(context) }
    val hotReposts = remember(worldVersion) { SeedLoader.getHotReposts(context) }
    val vPublishes = remember(worldVersion) { SeedLoader.getVPublishes(context) }
    val trendItems = remember(worldVersion) { SeedLoader.getTrendItems(context) }
    val users = remember(worldVersion) { SeedLoader.getUsers(context) }
    val subTabs = listOf("热点", "热问", "热转", "V发布", "指数")
    var selectedTab by remember { mutableStateOf(0) }

    Column(modifier = Modifier.fillMaxSize()) {
        // Search bar
        Row(
            modifier = Modifier.fillMaxWidth().padding(16.dp, 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedTextField(
                value = "",
                onValueChange = { },
                placeholder = { Text("大家正在搜", fontSize = 14.sp) },
                modifier = Modifier.weight(1f).height(44.dp).clickable { navController.navigate("search") },
                enabled = false,
                singleLine = true,
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) }
            )
            Spacer(modifier = Modifier.width(8.dp))
            Button(
                onClick = { navController.navigate("search") },
                colors = ButtonDefaults.buttonColors(containerColor = WeiboColors.Primary)
            ) { Text("搜索") }
        }

        // Hot search header
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(Icons.Default.LocalFireDepartment, contentDescription = null, tint = WeiboColors.Primary)
            Spacer(modifier = Modifier.width(4.dp))
            Text("微博热搜", fontWeight = FontWeight.Bold, fontSize = 18.sp)
        }

        // Sub tabs
        TabRow(selectedTabIndex = selectedTab) {
            subTabs.forEachIndexed { index, title ->
                Tab(selected = selectedTab == index, onClick = { selectedTab = index },
                    text = { Text(title, fontSize = 14.sp) })
            }
        }

        // Tab content
        when (selectedTab) {
            0 -> {
                // 热点 - Hot search list
                LazyColumn(modifier = Modifier.fillMaxSize()) {
                    itemsIndexed(hotSearches) { index, item ->
                        Row(
                            modifier = Modifier.fillMaxWidth()
                                .clickable { navController.navigate("search_results/${item.title}") }
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "${item.rank}",
                                fontSize = 18.sp,
                                fontWeight = FontWeight.Bold,
                                color = when {
                                    index < 3 -> WeiboColors.HotTag
                                    else -> WeiboColors.TextSecondary
                                },
                                modifier = Modifier.width(30.dp)
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(item.title, fontSize = 16.sp, fontWeight = if (index < 3) FontWeight.Bold else FontWeight.Normal)
                                    if (item.tag.isNotEmpty()) {
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text(item.tag, fontSize = 11.sp,
                                            color = when (item.tag) {
                                                "沸" -> WeiboColors.BoilTag
                                                "热" -> WeiboColors.HotTag
                                                "爆" -> WeiboColors.BoilTag
                                                "新" -> WeiboColors.NewTag
                                                else -> WeiboColors.TextSecondary
                                            },
                                            fontWeight = FontWeight.Bold)
                                    }
                                }
                                Text("${SeedLoader.formatCount(item.viewCount)}次浏览", fontSize = 12.sp,
                                    color = WeiboColors.TextSecondary)
                            }
                        }
                        Divider(color = WeiboColors.Divider, modifier = Modifier.padding(start = 58.dp))
                    }
                }
            }
            1 -> {
                // 热问 - Hot questions list
                LazyColumn(modifier = Modifier.fillMaxSize()) {
                    itemsIndexed(hotQuestions) { index, question ->
                        Column(
                            modifier = Modifier.fillMaxWidth()
                                .clickable { navController.navigate("search_results/${question.question}") }
                                .padding(horizontal = 16.dp, vertical = 14.dp)
                        ) {
                            Text(question.question, fontSize = 16.sp, fontWeight = FontWeight.Medium)
                            Spacer(modifier = Modifier.height(4.dp))
                            Row {
                                Text("${SeedLoader.formatCount(question.answerCount.toLong())}回答", fontSize = 12.sp,
                                    color = WeiboColors.TextSecondary)
                                Spacer(modifier = Modifier.width(16.dp))
                                Text("${SeedLoader.formatCount(question.viewCount)}次浏览", fontSize = 12.sp,
                                    color = WeiboColors.TextSecondary)
                            }
                        }
                        Divider(color = WeiboColors.Divider)
                    }
                }
            }
            2 -> {
                // 热转 - Hot reposts list
                LazyColumn(modifier = Modifier.fillMaxSize()) {
                    itemsIndexed(hotReposts) { index, repost ->
                        val user = users.find { it.id == repost.userId }
                        Row(
                            modifier = Modifier.fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            Box(
                                modifier = Modifier.size(40.dp)
                                    .clip(CircleShape)
                                    .background(Color(0xFFE0E0E0)),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(user?.nickname?.take(1) ?: "?", fontSize = 16.sp)
                            }
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(user?.nickname ?: "用户", fontSize = 14.sp, fontWeight = FontWeight.Bold,
                                    color = WeiboColors.Primary)
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(repost.content, fontSize = 15.sp, maxLines = 3)
                                Spacer(modifier = Modifier.height(4.dp))
                                Text("${SeedLoader.formatCount(repost.repostCount.toLong())}次转发", fontSize = 12.sp,
                                    color = WeiboColors.TextSecondary)
                            }
                        }
                        Divider(color = WeiboColors.Divider)
                    }
                }
            }
            3 -> {
                // V发布 - V publishes list
                LazyColumn(modifier = Modifier.fillMaxSize()) {
                    itemsIndexed(vPublishes) { index, pub ->
                        val user = users.find { it.id == pub.userId }
                        Row(
                            modifier = Modifier.fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            Box(
                                modifier = Modifier.size(40.dp)
                                    .clip(CircleShape)
                                    .background(Color(0xFFE0E0E0)),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(user?.nickname?.take(1) ?: "?", fontSize = 16.sp)
                            }
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(user?.nickname ?: "用户", fontSize = 14.sp, fontWeight = FontWeight.Bold,
                                    color = WeiboColors.Primary)
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(pub.content, fontSize = 15.sp, maxLines = 3)
                                Spacer(modifier = Modifier.height(4.dp))
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Icons.Default.ThumbUp, contentDescription = null,
                                        modifier = Modifier.size(14.dp), tint = WeiboColors.TextSecondary)
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("${SeedLoader.formatCount(pub.likeCount.toLong())}", fontSize = 12.sp,
                                        color = WeiboColors.TextSecondary)
                                }
                            }
                        }
                        Divider(color = WeiboColors.Divider)
                    }
                }
            }
            4 -> {
                // 指数 - Trend items list
                LazyColumn(modifier = Modifier.fillMaxSize()) {
                    itemsIndexed(trendItems) { index, trend ->
                        Row(
                            modifier = Modifier.fillMaxWidth()
                                .clickable { navController.navigate("search_results/${trend.keyword}") }
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "${index + 1}",
                                fontSize = 18.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (index < 3) WeiboColors.HotTag else WeiboColors.TextSecondary,
                                modifier = Modifier.width(30.dp)
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(trend.keyword, fontSize = 16.sp, fontWeight = FontWeight.Medium)
                                Spacer(modifier = Modifier.height(4.dp))
                                Text("指数: ${SeedLoader.formatCount(trend.indexValue)}", fontSize = 12.sp,
                                    color = WeiboColors.TextSecondary)
                            }
                            Text(
                                text = if (trend.trend == "上升") "↑" else "↓",
                                fontSize = 18.sp,
                                color = if (trend.trend == "上升") WeiboColors.HotTag else Color(0xFF4CAF50),
                                fontWeight = FontWeight.Bold
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(trend.change, fontSize = 12.sp,
                                color = if (trend.trend == "上升") WeiboColors.HotTag else Color(0xFF4CAF50))
                        }
                        Divider(color = WeiboColors.Divider)
                    }
                }
            }
        }
    }
}
