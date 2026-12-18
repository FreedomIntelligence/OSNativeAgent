package com.phoneuse.mweibo.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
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
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.navigation.NavController
import android.widget.Toast
import com.phoneuse.mweibo.data.WeiboDatabase
import com.phoneuse.mweibo.data.WorldBus
import com.phoneuse.mweibo.ui.theme.WeiboColors

@Composable
fun ProfileScreen(navController: NavController) {
    val context = LocalContext.current
    val db = remember { WeiboDatabase(context) }
    var refreshKey by remember { mutableStateOf(0) }
    val worldVersion by WorldBus.version.collectAsState()
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshKey++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val postCount = remember(refreshKey, worldVersion) { db.getUserPosts().size }
    val repostCount = remember(refreshKey, worldVersion) { db.getReposts().size }
    val followCount = remember(refreshKey, worldVersion) { db.getFollows().size }
    val likeCount = remember(refreshKey, worldVersion) { db.getLikes().size }
    val collectCount = remember(refreshKey, worldVersion) { db.getCollections().size }

    LazyColumn(modifier = Modifier.fillMaxSize().background(Color.White)) {
        item {
            // Top bar
            Row(
                modifier = Modifier.fillMaxWidth().padding(8.dp),
                horizontalArrangement = Arrangement.End
            ) {
                IconButton(onClick = { navController.navigate("settings") }) {
                    Icon(Icons.Default.Settings, contentDescription = "设置")
                }
            }
        }

        item {
            Column(modifier = Modifier.padding(16.dp)) {
                // Avatar + Name
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(modifier = Modifier.size(72.dp).clip(CircleShape).background(WeiboColors.Primary),
                        contentAlignment = Alignment.Center) {
                        Text("我", color = Color.White, fontSize = 28.sp)
                    }
                    Spacer(modifier = Modifier.width(16.dp))
                    Column {
                        Text("微博用户", fontSize = 20.sp, fontWeight = FontWeight.Bold)
                        Text("IP属地：北京", fontSize = 13.sp, color = WeiboColors.TextSecondary)
                    }
                }

                // Stats
                Spacer(modifier = Modifier.height(16.dp))
                Row(horizontalArrangement = Arrangement.SpaceEvenly, modifier = Modifier.fillMaxWidth()) {
                    ProfileStat("关注", "$followCount") { navController.navigate("my_follows") }
                    ProfileStat("微博", "${postCount + repostCount}") { navController.navigate("my_posts") }
                    ProfileStat("点赞", "$likeCount") { navController.navigate("my_likes") }
                }

                Spacer(modifier = Modifier.height(16.dp))
                Text("当前账户资料为只读", color = WeiboColors.TextSecondary, fontSize = 13.sp)
            }
        }

        // Service entries
        item {
            Divider(color = WeiboColors.Divider, thickness = 8.dp)
            Column(modifier = Modifier.padding(16.dp)) {
                Text("我的服务", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.height(12.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    ServiceItem(Icons.Default.Favorite, "赞", "$likeCount") { navController.navigate("my_likes") }
                    ServiceItem(Icons.Default.Star, "收藏", "$collectCount") { navController.navigate("my_collections") }
                    ServiceItem(Icons.Default.People, "关注", "$followCount") { navController.navigate("my_follows") }
                    ServiceItem(Icons.Default.Article, "微博", "${postCount + repostCount}") { navController.navigate("my_posts") }
                }
            }
        }

        // Menu items
        item {
            Divider(color = WeiboColors.Divider, thickness = 8.dp)
            ProfileMenuItem(Icons.Default.Bookmark, "我的收藏") { navController.navigate("my_collections") }
            ProfileMenuItem(Icons.Default.ThumbUp, "我的赞") { navController.navigate("my_likes") }
            ProfileMenuItem(Icons.Default.Comment, "我的评论") { navController.navigate("my_comments") }
            ProfileMenuItem(Icons.Default.People, "我的关注") { navController.navigate("my_follows") }
            ProfileMenuItem(Icons.Default.Settings, "设置") { navController.navigate("settings") }
        }
    }
}

@Composable
fun ProfileStat(label: String, count: String, onClick: () -> Unit = {}) {
    Column(horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.clickable(onClick = onClick)) {
        Text(count, fontSize = 18.sp, fontWeight = FontWeight.Bold)
        Text(label, fontSize = 13.sp, color = WeiboColors.TextSecondary)
    }
}

@Composable
fun ServiceItem(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, count: String, onClick: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.clickable(onClick = onClick).padding(8.dp)) {
        Icon(icon, contentDescription = label, tint = WeiboColors.Primary, modifier = Modifier.size(28.dp))
        Spacer(modifier = Modifier.height(4.dp))
        Text(label, fontSize = 13.sp)
        Text(count, fontSize = 11.sp, color = WeiboColors.TextSecondary)
    }
}

@Composable
fun ProfileMenuItem(icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = title, tint = WeiboColors.TextSecondary, modifier = Modifier.size(24.dp))
        Spacer(modifier = Modifier.width(16.dp))
        Text(title, fontSize = 16.sp, modifier = Modifier.weight(1f))
        Icon(Icons.Default.ChevronRight, contentDescription = null, tint = WeiboColors.TextSecondary)
    }
    Divider(color = WeiboColors.Divider)
}
