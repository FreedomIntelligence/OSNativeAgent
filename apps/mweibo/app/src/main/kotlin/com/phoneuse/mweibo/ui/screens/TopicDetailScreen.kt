package com.phoneuse.mweibo.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import com.phoneuse.mweibo.data.*
import com.phoneuse.mweibo.ui.theme.WeiboColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TopicDetailScreen(navController: NavController, topicName: String) {
    val context = LocalContext.current
    val topic = remember { SeedLoader.getTopic(context, topicName) }
    val relatedPosts = remember { SeedLoader.searchPosts(context, topicName) }
    val users = remember { SeedLoader.getUsers(context) }
    val db = remember { WeiboDatabase(context) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("#${topicName}#", fontSize = 16.sp) },
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "返回")
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(modifier = Modifier.fillMaxSize().padding(padding)) {
            // Topic header
            item {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("#${topicName}#", fontSize = 22.sp, fontWeight = FontWeight.Bold)
                    if (topic != null) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(topic.description, fontSize = 14.sp, color = WeiboColors.TextSecondary)
                        Spacer(modifier = Modifier.height(8.dp))
                        Row {
                            Text("${SeedLoader.formatCount(topic.discussionCount)}讨论  ",
                                fontSize = 14.sp, color = WeiboColors.TextSecondary)
                            Text("${SeedLoader.formatCount(topic.readCount)}阅读",
                                fontSize = 14.sp, color = WeiboColors.TextSecondary)
                        }
                    }
                }
                Divider(color = WeiboColors.Divider, thickness = 8.dp)
            }

            // Related posts
            items(relatedPosts) { post ->
                val author = users.find { it.id == post.userId }
                PostCard(post, author, db,
                    onClick = { navController.navigate("post/${post.id}") },
                    onUserClick = { navController.navigate("user/${post.userId}") },
                    onRepost = { navController.navigate("repost/${post.id}") },
                    onComment = { navController.navigate("post/${post.id}") })
                Divider(color = WeiboColors.Divider, thickness = 8.dp)
            }

            if (relatedPosts.isEmpty()) {
                item {
                    Box(modifier = Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                        Text("暂无相关微博", color = WeiboColors.TextSecondary)
                    }
                }
            }
        }
    }
}
