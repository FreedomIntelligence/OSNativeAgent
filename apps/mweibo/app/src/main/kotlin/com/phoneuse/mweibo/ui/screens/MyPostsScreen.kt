package com.phoneuse.mweibo.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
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
import com.phoneuse.mweibo.data.WeiboDatabase
import com.phoneuse.mweibo.data.formatPostTime
import com.phoneuse.mweibo.ui.theme.WeiboColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MyPostsScreen(navController: NavController) {
    val context = LocalContext.current
    val db = remember { WeiboDatabase(context) }
    val userPosts = remember { db.getUserPosts() }
    val userReposts = remember { db.getReposts() }
    val posts = remember { SeedLoader.getPosts(context) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("我的微博", fontWeight = FontWeight.Bold) },
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "返回")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.White)
            )
        }
    ) { padding ->
        if (userPosts.isEmpty() && userReposts.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentAlignment = Alignment.Center
            ) {
                Text("暂无微博", color = WeiboColors.TextSecondary, fontSize = 16.sp)
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(padding)
            ) {
                // User's original posts
                items(userPosts) { post ->
                    Card(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                        shape = RoundedCornerShape(12.dp),
                        colors = CardDefaults.cardColors(containerColor = Color.White),
                        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(
                                    modifier = Modifier.size(36.dp).clip(CircleShape)
                                        .background(WeiboColors.Primary),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text("我", color = Color.White, fontSize = 14.sp)
                                }
                                Spacer(modifier = Modifier.width(8.dp))
                                Column {
                                    Text("微博用户", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                                    Text(formatPostTime(post.createdAt), fontSize = 12.sp, color = WeiboColors.TextSecondary)
                                }
                            }
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(post.content, fontSize = 15.sp)
                            if (!post.topic.isNullOrEmpty()) {
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    "#${post.topic}#",
                                    fontSize = 13.sp,
                                    color = WeiboColors.Primary
                                )
                            }
                        }
                    }
                }

                // User's reposts
                items(userReposts) { repost ->
                    val originalPost = posts.find { it.id == repost.originalPostId }
                    Card(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                        shape = RoundedCornerShape(12.dp),
                        colors = CardDefaults.cardColors(containerColor = Color.White),
                        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(
                                    modifier = Modifier.size(36.dp).clip(CircleShape)
                                        .background(WeiboColors.Primary),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text("我", color = Color.White, fontSize = 14.sp)
                                }
                                Spacer(modifier = Modifier.width(8.dp))
                                Column {
                                    Text("微博用户", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                                    Text(formatPostTime(repost.createdAt), fontSize = 12.sp, color = WeiboColors.TextSecondary)
                                }
                                Spacer(modifier = Modifier.weight(1f))
                                Text("转发", fontSize = 12.sp, color = WeiboColors.Primary,
                                    modifier = Modifier
                                        .background(WeiboColors.Primary.copy(alpha = 0.1f), RoundedCornerShape(4.dp))
                                        .padding(horizontal = 6.dp, vertical = 2.dp))
                            }
                            if (repost.content.isNotEmpty()) {
                                Spacer(modifier = Modifier.height(8.dp))
                                Text(repost.content, fontSize = 15.sp)
                            }
                            // Show original post content
                            if (originalPost != null) {
                                Spacer(modifier = Modifier.height(8.dp))
                                Surface(
                                    color = Color(0xFFF5F5F5),
                                    shape = RoundedCornerShape(8.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(modifier = Modifier.padding(12.dp)) {
                                        val originalUsers = SeedLoader.getUsers(context)
                                        val originalAuthor = originalUsers.find { it.id == originalPost.userId }
                                        Text(
                                            "@${originalAuthor?.nickname ?: "未知用户"}: ${originalPost.content}",
                                            fontSize = 13.sp,
                                            color = WeiboColors.TextSecondary,
                                            maxLines = 3
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
