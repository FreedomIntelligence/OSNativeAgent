package com.phoneuse.mweibo.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import android.widget.Toast
import com.phoneuse.mweibo.data.*
import com.phoneuse.mweibo.ui.theme.WeiboColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UserProfileScreen(navController: NavController, userId: Int) {
    val context = LocalContext.current
    val worldVersion by WorldBus.version.collectAsState()
    val user = remember(worldVersion, userId) { SeedLoader.getUser(context, userId) }
    val userPosts = remember(worldVersion, userId) { SeedLoader.getPostsForUser(context, userId) }
    val users = remember(worldVersion, userId) { SeedLoader.getUsers(context) }
    val db = remember { WeiboDatabase(context) }
    var isFollowed by remember(WorldBus.version.collectAsState().value) { mutableStateOf(db.isFollowed(userId)) }
    var selectedTab by remember { mutableStateOf(0) }

    if (user == null) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("用户不存在")
        }
        return
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { },
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    IconButton(onClick = { navController.navigate("search") }) { Icon(Icons.Default.Search, contentDescription = "搜索") }
                }
            )
        },
        bottomBar = {
            Row(
                modifier = Modifier.fillMaxWidth().background(Color.White).padding(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = { navController.navigate("dm/$userId") }) {
                    Icon(Icons.Default.Mail, contentDescription = "私信")
                }
                IconButton(onClick = {
                    val share = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(android.content.Intent.EXTRA_TEXT, "推荐关注：${user.nickname}")
                    }
                    context.startActivity(android.content.Intent.createChooser(share, "推荐给好友"))
                }) {
                    Icon(Icons.Default.ThumbUp, contentDescription = "推荐")
                }
                Spacer(modifier = Modifier.weight(1f))
                Button(
                    onClick = {
                        if (isFollowed) { db.removeFollow(userId); isFollowed = false }
                        else { db.addFollow(userId); isFollowed = true }
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isFollowed) Color(0xFFE0E0E0) else WeiboColors.Primary
                    )
                ) {
                    Text(if (isFollowed) "已关注" else "+ 关注",
                        color = if (isFollowed) WeiboColors.TextSecondary else Color.White)
                }
            }
        }
    ) { padding ->
        LazyColumn(modifier = Modifier.fillMaxSize().padding(padding)) {
            item {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(modifier = Modifier.size(72.dp).clip(CircleShape).background(parseColor(user.avatarColor)),
                            contentAlignment = Alignment.Center) {
                            Text(user.nickname.take(1), fontSize = 28.sp)
                        }
                        Spacer(modifier = Modifier.width(16.dp))
                        Column {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(user.nickname, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                                if (user.isVerified) {
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Icon(Icons.Default.Verified, contentDescription = "V",
                                        tint = WeiboColors.VerifiedOrange, modifier = Modifier.size(20.dp))
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))
                    Row {
                        Text("${SeedLoader.formatCount(user.followersCount)} ", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                        Text("粉丝  ", fontSize = 14.sp, color = WeiboColors.TextSecondary)
                        Text("${user.followingCount} ", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                        Text("关注  ", fontSize = 14.sp, color = WeiboColors.TextSecondary)
                        Text("${SeedLoader.formatCount(user.likesReceivedCount)} ", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                        Text("转评赞", fontSize = 14.sp, color = WeiboColors.TextSecondary)
                    }

                    Spacer(modifier = Modifier.height(8.dp))
                    Text(user.bio, fontSize = 14.sp, color = WeiboColors.TextSecondary)
                    Text("IP属地：${user.ipLocation}", fontSize = 13.sp, color = WeiboColors.TextSecondary,
                        modifier = Modifier.padding(top = 4.dp))
                }
            }

            // Tabs
            item {
                val tabs = listOf("精选", "微博", "视频", "相册", "文章")
                TabRow(selectedTabIndex = selectedTab) {
                    tabs.forEachIndexed { index, title ->
                        Tab(selected = selectedTab == index, onClick = { selectedTab = index },
                            text = { Text(title, fontSize = 14.sp) })
                    }
                }
            }

            when (selectedTab) {
                0 -> {
                    // Tab 0 - 精选: show all user posts
                    item {
                        if (userPosts.isNotEmpty()) {
                            Text("她的热门内容", fontSize = 14.sp, fontWeight = FontWeight.Bold,
                                color = WeiboColors.TextSecondary,
                                modifier = Modifier.padding(16.dp, 12.dp, 16.dp, 4.dp))
                        }
                    }
                    items(userPosts) { post ->
                        val author = users.find { it.id == post.userId }
                        PostCard(post, author, db,
                            onClick = { navController.navigate("post/${post.id}") },
                            onUserClick = { },
                            onRepost = { navController.navigate("repost/${post.id}") },
                            onComment = { navController.navigate("post/${post.id}") })
                        Divider(color = WeiboColors.Divider, thickness = 8.dp)
                    }
                }
                1 -> {
                    // Tab 1 - 微博: show all user posts (text-only, no video indicator)
                    items(userPosts) { post ->
                        val author = users.find { it.id == post.userId }
                        PostCard(post, author, db,
                            onClick = { navController.navigate("post/${post.id}") },
                            onUserClick = { },
                            onRepost = { navController.navigate("repost/${post.id}") },
                            onComment = { navController.navigate("post/${post.id}") })
                        Divider(color = WeiboColors.Divider, thickness = 8.dp)
                    }
                }
                2 -> {
                    // Tab 2 - 视频: show video posts only
                    val videoPosts = userPosts.filter { it.isVideo }
                    if (videoPosts.isEmpty()) {
                        item {
                            Box(modifier = Modifier.fillMaxWidth().padding(48.dp),
                                contentAlignment = Alignment.Center) {
                                Text("暂无视频内容", color = WeiboColors.TextSecondary, fontSize = 14.sp)
                            }
                        }
                    } else {
                        items(videoPosts) { post ->
                            val author = users.find { it.id == post.userId }
                            PostCard(post, author, db,
                                onClick = { navController.navigate("post/${post.id}") },
                                onUserClick = { },
                                onRepost = { navController.navigate("repost/${post.id}") },
                                onComment = { navController.navigate("post/${post.id}") })
                            Divider(color = WeiboColors.Divider, thickness = 8.dp)
                        }
                    }
                }
                3 -> {
                    // Tab 3 - 相册: show grid of images from user's posts
                    val allImages = userPosts.flatMap { it.imageUrls }
                    if (allImages.isEmpty()) {
                        item {
                            Box(modifier = Modifier.fillMaxWidth().padding(48.dp),
                                contentAlignment = Alignment.Center) {
                                Text("暂无相册", color = WeiboColors.TextSecondary, fontSize = 14.sp)
                            }
                        }
                    } else {
                        item {
                            val rows = allImages.chunked(3)
                            Column(modifier = Modifier.padding(4.dp)) {
                                rows.forEach { rowImages ->
                                    Row(modifier = Modifier.fillMaxWidth()) {
                                        rowImages.forEach { imageUrl ->
                                            Box(
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .aspectRatio(1f)
                                                    .padding(2.dp)
                                                    .clip(RoundedCornerShape(4.dp))
                                                    .background(Color(0xFFE0E0E0)),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Icon(Icons.Default.Image, contentDescription = null,
                                                    tint = Color.White, modifier = Modifier.size(32.dp))
                                            }
                                        }
                                        // Fill remaining cells in the row
                                        repeat(3 - rowImages.size) {
                                            Spacer(modifier = Modifier.weight(1f).padding(2.dp))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                4 -> {
                    // Tab 4 - 文章: show posts with content > 100 chars as articles
                    val articles = userPosts.filter { it.content.length > 100 }
                    if (articles.isEmpty()) {
                        item {
                            Box(modifier = Modifier.fillMaxWidth().padding(48.dp),
                                contentAlignment = Alignment.Center) {
                                Text("暂无文章", color = WeiboColors.TextSecondary, fontSize = 14.sp)
                            }
                        }
                    } else {
                        items(articles) { post ->
                            Column(modifier = Modifier
                                .fillMaxWidth()
                                .clickable { navController.navigate("post/${post.id}") }
                                .padding(16.dp)) {
                                Text(post.content.take(30) + "...",
                                    fontWeight = FontWeight.Bold, fontSize = 16.sp,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(post.content, fontSize = 14.sp, color = WeiboColors.TextSecondary,
                                    maxLines = 3, overflow = TextOverflow.Ellipsis)
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(post.createdAt, fontSize = 12.sp, color = Color.Gray)
                            }
                            Divider(color = WeiboColors.Divider)
                        }
                    }
                }
            }
        }
    }
}

private fun parseColor(hex: String): Color = try { Color(android.graphics.Color.parseColor(hex)) } catch (e: Exception) { Color(0xFFE0E0E0) }
