package com.phoneuse.mweibo.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.phoneuse.mweibo.data.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MyCommentsScreen(navController: NavController) {
    val context = LocalContext.current
    val db = remember { WeiboDatabase(context) }
    val version by WorldBus.version.collectAsState()
    val comments = remember(version) { db.getUserComments() }
    val posts = remember(version) { SeedLoader.getPosts(context).associateBy { it.id } }
    Scaffold(topBar = {
        TopAppBar(title = { Text("我的评论") }, navigationIcon = {
            IconButton(onClick = { navController.popBackStack() }) {
                Icon(Icons.Default.ArrowBack, contentDescription = "返回")
            }
        })
    }) { padding ->
        if (comments.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                Text("暂无评论记录")
            }
        } else {
            LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                items(comments, key = { it.id }) { comment ->
                    val post = posts[comment.postId]
                    Card(Modifier.fillMaxWidth().then(if (post != null) Modifier.clickable { navController.navigate("post/${comment.postId}") } else Modifier)) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(formatPostTime(comment.createdAt), style = MaterialTheme.typography.labelMedium)
                            Text(comment.content, style = MaterialTheme.typography.bodyLarge)
                            Text(post?.let { "原微博：${it.content}" } ?: "原微博已不可用", maxLines = 3, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
        }
    }
}
