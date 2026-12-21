package com.phoneuse.mweibo.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.background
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SearchResultsScreen(navController: NavController, query: String) {
    val context = LocalContext.current
    val worldVersion by WorldBus.version.collectAsState()
    val matchedPosts = remember(worldVersion, query) { SeedLoader.searchPosts(context, query) }
    val matchedUsers = remember(worldVersion, query) { SeedLoader.searchUsers(context, query) }
    val matchedTopics = remember(worldVersion, query) { SeedLoader.searchTopics(context, query) }
    val users = remember(worldVersion, query) { SeedLoader.getUsers(context) }
    val db = remember { WeiboDatabase(context) }
    var selectedTab by remember { mutableStateOf(0) }
    val tabs = listOf("综合", "用户", "话题")

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(query, fontSize = 16.sp) },
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "返回")
                    }
                }
            )
        }
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            TabRow(selectedTabIndex = selectedTab) {
                tabs.forEachIndexed { index, title ->
                    Tab(selected = selectedTab == index, onClick = { selectedTab = index },
                        text = { Text(title) })
                }
            }

            when (selectedTab) {
                0 -> LazyColumn {
                    if (matchedUsers.isNotEmpty()) {
                        item {
                            Text("相关用户", fontSize = 14.sp, fontWeight = FontWeight.Bold,
                                color = WeiboColors.TextSecondary,
                                modifier = Modifier.padding(16.dp, 12.dp, 16.dp, 4.dp))
                        }
                        items(matchedUsers.take(3)) { user ->
                            UserResultItem(user, navController, db)
                            Divider(color = WeiboColors.Divider)
                        }
                    }
                    if (matchedTopics.isNotEmpty()) {
                        item {
                            Text("相关话题", fontSize = 14.sp, fontWeight = FontWeight.Bold,
                                color = WeiboColors.TextSecondary,
                                modifier = Modifier.padding(16.dp, 12.dp, 16.dp, 4.dp))
                        }
                        items(matchedTopics.take(3)) { topic ->
                            TopicResultItem(topic, navController)
                            Divider(color = WeiboColors.Divider)
                        }
                    }
                    if (matchedPosts.isNotEmpty()) {
                        item {
                            Text("相关微博", fontSize = 14.sp, fontWeight = FontWeight.Bold,
                                color = WeiboColors.TextSecondary,
                                modifier = Modifier.padding(16.dp, 12.dp, 16.dp, 4.dp))
                        }
                        items(matchedPosts) { post ->
                            val author = users.find { it.id == post.userId }
                            PostCard(post, author, db,
                                onClick = { navController.navigate("post/${post.id}") },
                                onUserClick = { navController.navigate("user/${post.userId}") },
                                onRepost = { navController.navigate("repost/${post.id}") },
                                onComment = { navController.navigate("post/${post.id}") })
                            Divider(color = WeiboColors.Divider, thickness = 8.dp)
                        }
                    }
                    if (matchedPosts.isEmpty() && matchedUsers.isEmpty() && matchedTopics.isEmpty()) {
                        item {
                            Box(modifier = Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                                Text("未找到相关内容", color = WeiboColors.TextSecondary)
                            }
                        }
                    }
                }
                1 -> LazyColumn {
                    items(matchedUsers) { user ->
                        UserResultItem(user, navController, db)
                        Divider(color = WeiboColors.Divider)
                    }
                }
                2 -> LazyColumn {
                    items(matchedTopics) { topic ->
                        TopicResultItem(topic, navController)
                        Divider(color = WeiboColors.Divider)
                    }
                }
            }
        }
    }
}

@Composable
fun UserResultItem(user: User, navController: NavController, db: WeiboDatabase) {
    var isFollowed by remember(WorldBus.version.collectAsState().value) { mutableStateOf(db.isFollowed(user.id)) }
    Row(
        modifier = Modifier.fillMaxWidth().clickable { navController.navigate("user/${user.id}") }.padding(16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(modifier = Modifier.size(48.dp).clip(CircleShape).background(Color(0xFFE0E0E0)),
            contentAlignment = Alignment.Center) {
            Text(user.nickname.take(1), fontSize = 18.sp)
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(user.nickname, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                if (user.isVerified) {
                    Spacer(modifier = Modifier.width(4.dp))
                    Icon(Icons.Default.Verified, contentDescription = "V", tint = WeiboColors.VerifiedOrange,
                        modifier = Modifier.size(16.dp))
                }
            }
            Text("粉丝 ${SeedLoader.formatCount(user.followersCount)}", fontSize = 13.sp, color = WeiboColors.TextSecondary)
            Text(user.bio, fontSize = 13.sp, color = WeiboColors.TextSecondary, maxLines = 1)
        }
        Button(
            onClick = {
                if (isFollowed) { db.removeFollow(user.id); isFollowed = false }
                else { db.addFollow(user.id); isFollowed = true }
            },
            colors = ButtonDefaults.buttonColors(
                containerColor = if (isFollowed) Color(0xFFE0E0E0) else WeiboColors.Primary
            )
        ) {
            Text(if (isFollowed) "已关注" else "+关注",
                color = if (isFollowed) WeiboColors.TextSecondary else Color.White)
        }
    }
}

@Composable
fun TopicResultItem(topic: Topic, navController: NavController) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable { navController.navigate("topic/${topic.name}") }.padding(16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(Icons.Default.Tag, contentDescription = null, tint = WeiboColors.Primary, modifier = Modifier.size(24.dp))
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text("#${topic.name}#", fontWeight = FontWeight.Bold, fontSize = 16.sp)
            Text("${SeedLoader.formatCount(topic.discussionCount)}讨论  ${SeedLoader.formatCount(topic.readCount)}阅读",
                fontSize = 13.sp, color = WeiboColors.TextSecondary)
        }
    }
}
