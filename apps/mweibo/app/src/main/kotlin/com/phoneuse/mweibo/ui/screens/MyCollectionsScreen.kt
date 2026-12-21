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
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.phoneuse.mweibo.data.*
import com.phoneuse.mweibo.ui.theme.WeiboColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MyCollectionsScreen(navController: NavController) {
    val context = LocalContext.current
    val db = remember { WeiboDatabase(context) }
    val users = remember { SeedLoader.getUsers(context) }
    var refreshKey by remember { mutableStateOf(0) }

    LaunchedEffect(Unit) { refreshKey++ }

    val collections = remember(refreshKey) { db.getCollections() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("我的收藏") },
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "返回")
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(modifier = Modifier.fillMaxSize().padding(padding)) {
            items(collections) { collection ->
                val post = SeedLoader.getPost(context, collection.postId)
                if (post != null) {
                    val author = users.find { it.id == post.userId }
                    PostCard(post, author, db,
                        onClick = { navController.navigate("post/${post.id}") },
                        onUserClick = { navController.navigate("user/${post.userId}") },
                        onRepost = { navController.navigate("repost/${post.id}") },
                        onComment = { navController.navigate("post/${post.id}") })
                    Divider(color = WeiboColors.Divider, thickness = 8.dp)
                }
            }

            if (collections.isEmpty()) {
                item {
                    Box(modifier = Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                        Text("暂无收藏", color = WeiboColors.TextSecondary)
                    }
                }
            }
        }
    }
}
