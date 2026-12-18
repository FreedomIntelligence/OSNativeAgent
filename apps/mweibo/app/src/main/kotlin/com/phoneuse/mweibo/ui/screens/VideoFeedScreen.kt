package com.phoneuse.mweibo.ui.screens

import android.widget.Toast
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.navigation.NavController
import com.phoneuse.mweibo.data.*
import com.phoneuse.mweibo.ui.components.WeiboVideoPlayer
import com.phoneuse.mweibo.ui.theme.WeiboColors

@Composable
fun VideoFeedScreen(navController: NavController) {
    val context = LocalContext.current
    val users = remember { SeedLoader.getUsers(context) }
    val db = remember { WeiboDatabase(context) }
    var selectedTopTab by remember { mutableStateOf(1) }
    val topTabs = listOf("关注", "热门", "同城")
    val categories = listOf("舞蹈", "音乐", "汽车", "榜单", "明星", "美食", "搞笑", "游戏")
    var selectedCat by remember { mutableStateOf(-1) }
    var refreshKey by remember { mutableStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshKey++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val followedIds = remember(refreshKey) { db.getFollows().map { it.userId }.toSet() }

    val videoPosts = remember(selectedTopTab, selectedCat, refreshKey) {
        val basePosts = when (selectedTopTab) {
            0 -> SeedLoader.getVideoPosts(context).filter { it.userId in followedIds } // 关注
            2 -> SeedLoader.getPostsByCategory(context, "同城").take(15) // 同城
            else -> SeedLoader.getVideoPosts(context) // 热门
        }
        if (selectedCat >= 0 && selectedCat < categories.size) {
            basePosts.filter { it.videoCategory == categories[selectedCat] }
        } else {
            basePosts
        }
    }

    Column(modifier = Modifier.fillMaxSize().background(Color.White)) {
        // Top tabs
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            topTabs.forEachIndexed { index, tab ->
                Text(
                    text = tab,
                    fontSize = if (index == selectedTopTab) 18.sp else 16.sp,
                    fontWeight = if (index == selectedTopTab) FontWeight.Bold else FontWeight.Normal,
                    color = if (index == selectedTopTab) WeiboColors.TextPrimary else WeiboColors.TextSecondary,
                    modifier = Modifier.clickable { selectedTopTab = index }.padding(horizontal = 12.dp)
                )
            }
            Spacer(modifier = Modifier.weight(1f))
            Icon(Icons.Default.Edit, contentDescription = "发布", tint = WeiboColors.Primary,
                modifier = Modifier.clickable { navController.navigate("publish") })
        }

        // Category bar
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp)
        ) {
            categories.forEachIndexed { index, cat ->
                Text(
                    text = cat,
                    fontSize = 14.sp,
                    color = if (index == selectedCat) WeiboColors.Primary else WeiboColors.TextSecondary,
                    fontWeight = if (index == selectedCat) FontWeight.Bold else FontWeight.Normal,
                    modifier = Modifier.clickable { selectedCat = index }.padding(horizontal = 12.dp, vertical = 8.dp)
                )
            }
        }
        Divider(color = WeiboColors.Divider)

        // Video feed
        LazyColumn(modifier = Modifier.fillMaxSize()) {
            itemsIndexed(videoPosts) { index, post ->
                val author = users.find { it.id == post.userId }
                VideoCard(
                    post = post,
                    author = author,
                    db = db,
                    showPlayer = index == 0, // only first card auto-plays video
                    onUserClick = { navController.navigate("user/${post.userId}") },
                    onPostClick = { navController.navigate("post/${post.id}") },
                    onRepost = { navController.navigate("repost/${post.id}") }
                )
                Divider(color = WeiboColors.Divider, thickness = 8.dp)
            }
        }
    }
}

private fun parseColor(hex: String): Color = try { Color(android.graphics.Color.parseColor(hex)) } catch (e: Exception) { Color(0xFFE0E0E0) }

@Composable
private fun VideoCard(
    post: Post,
    author: User?,
    db: WeiboDatabase,
    showPlayer: Boolean,
    onUserClick: () -> Unit,
    onPostClick: () -> Unit,
    onRepost: () -> Unit
) {
    var isLiked by remember(WorldBus.version.collectAsState().value) { mutableStateOf(db.isLiked("post", post.id)) }
    val likeCount = db.effectiveLikeCount("post", post.id, post.likeCount)

    Column(modifier = Modifier.fillMaxWidth().background(Color.White)) {
        // Author row
        Row(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier.size(36.dp).clip(CircleShape)
                    .background(parseColor(author?.avatarColor ?: "#E0E0E0")).clickable(onClick = onUserClick),
                contentAlignment = Alignment.Center
            ) {
                Text(author?.nickname?.take(1) ?: "?", fontSize = 14.sp, color = Color.White)
            }
            Spacer(modifier = Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        author?.nickname ?: "未知用户",
                        fontWeight = FontWeight.Bold, fontSize = 14.sp,
                        modifier = Modifier.clickable(onClick = onUserClick)
                    )
                    if (author?.isVerified == true) {
                        Spacer(modifier = Modifier.width(4.dp))
                        Icon(
                            Icons.Default.Verified, "V",
                            tint = WeiboColors.VerifiedOrange, modifier = Modifier.size(14.dp)
                        )
                    }
                }
                Text(post.createdAt, fontSize = 11.sp, color = WeiboColors.TextSecondary)
            }
        }

        // Content text (above video)
        Text(
            post.content,
            fontSize = 14.sp,
            color = WeiboColors.TextPrimary,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 12.dp).clickable(onClick = onPostClick)
        )

        Spacer(modifier = Modifier.height(8.dp))

        // Video player area
        if (showPlayer) {
            WeiboVideoPlayer(modifier = Modifier.fillMaxWidth())
        } else {
            // Video thumbnail placeholder — black box with play icon
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f)
                    .background(Color(0xFF1A1A1A))
                    .clickable(onClick = onPostClick),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    Icons.Default.PlayCircle,
                    contentDescription = "播放",
                    tint = Color.White.copy(alpha = 0.8f),
                    modifier = Modifier.size(56.dp)
                )
                // Duration badge
                Box(
                    modifier = Modifier.align(Alignment.BottomEnd)
                        .padding(8.dp)
                        .background(Color.Black.copy(alpha = 0.6f), shape = androidx.compose.foundation.shape.RoundedCornerShape(4.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                ) {
                    Text("01:${15 + post.id % 45}", color = Color.White, fontSize = 11.sp)
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        // Action bar
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.SpaceAround
        ) {
            Row(
                modifier = Modifier.clickable(onClick = onRepost),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Default.Repeat, "转发", tint = WeiboColors.TextSecondary, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(4.dp))
                Text(SeedLoader.formatCount(db.effectiveRepostCount(post.id, post.repostCount).toLong()), fontSize = 12.sp, color = WeiboColors.TextSecondary)
            }
            Row(
                modifier = Modifier.clickable(onClick = onPostClick),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Default.ChatBubbleOutline, "评论", tint = WeiboColors.TextSecondary, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(4.dp))
                Text(SeedLoader.formatCount(db.effectiveCommentCount(post.id, post.commentCount).toLong()), fontSize = 12.sp, color = WeiboColors.TextSecondary)
            }
            Row(
                modifier = Modifier.toggleable(value = isLiked, role = Role.Checkbox) {
                    if (isLiked) { db.removeLike("post", post.id); isLiked = false }
                    else { db.addLike("post", post.id); isLiked = true }
                },
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    if (isLiked) Icons.Default.ThumbUp else Icons.Default.ThumbUpOffAlt,
                    "赞",
                    tint = if (isLiked) WeiboColors.LikeRed else WeiboColors.TextSecondary,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    SeedLoader.formatCount(likeCount.toLong()), fontSize = 12.sp,
                    color = if (isLiked) WeiboColors.LikeRed else WeiboColors.TextSecondary
                )
            }
        }

        Spacer(modifier = Modifier.height(4.dp))
    }
}
