package com.phoneuse.mweibo.ui.screens

import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import android.widget.Toast
import com.phoneuse.mweibo.data.*
import com.phoneuse.mweibo.ui.theme.WeiboColors

@Composable
fun HomeFeedScreen(navController: NavController) {
    val context = LocalContext.current
    // DMW C2 adaptation (see ADAPTATION.md): re-read the database when the world
    // changes (RESET/INJECT bumps WorldBus) or when the screen resumes.
    val worldVersion by WorldBus.version.collectAsState()
    val feedItems = remember(worldVersion) { SeedLoader.getFeedItems(context) }
    val posts = remember(worldVersion) { SeedLoader.getPosts(context) }
    val users = remember(worldVersion) { SeedLoader.getUsers(context) }
    val db = remember { WeiboDatabase(context) }
    var refreshKey by remember { mutableStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshKey++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    var selectedTopTab by remember { mutableStateOf(1) }
    val topTabs = listOf("关注", "推荐", "热门")
    val subTabs = listOf("热门", "同城", "实时", "榜单", "视频")
    var selectedSubTab by remember { mutableStateOf(0) }

    val userPosts = remember(refreshKey, worldVersion) { db.getUserPosts() }
    val followedUserIds = remember(refreshKey) { db.getFollows().map { it.userId }.toSet() }

    val displayPosts = remember(selectedTopTab, selectedSubTab, refreshKey, worldVersion) {
        val feedPostIds = feedItems.map { it.postId }
        val feedPosts = feedPostIds.mapNotNull { id -> posts.find { it.id == id } }
        when (selectedTopTab) {
            0 -> posts.filter { it.userId in followedUserIds } // 关注 tab: only followed users
            1 -> when (selectedSubTab) {
                0 -> feedPosts // 热门: show all feed posts
                1 -> SeedLoader.getPostsByCategory(context, "同城")
                2 -> SeedLoader.getPostsByCategory(context, "实时")
                3 -> SeedLoader.getPostsByCategory(context, "榜单")
                4 -> SeedLoader.getPostsByCategory(context, "视频")
                else -> feedPosts
            }
            else -> feedPosts
        }
    }

    Column(modifier = Modifier.fillMaxSize().background(Color.White)) {
        // Top bar
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(Icons.Default.CheckBoxOutlineBlank, contentDescription = "签到",
                modifier = Modifier.size(24.dp).clickable { Toast.makeText(context, "签到服务暂不可用", Toast.LENGTH_SHORT).show() }, tint = WeiboColors.TextSecondary)
            Spacer(modifier = Modifier.weight(1f))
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
            Icon(Icons.Default.LocalFireDepartment, contentDescription = "热门",
                tint = WeiboColors.Primary, modifier = Modifier.size(24.dp).clickable { navController.navigate("discover") })
            Spacer(modifier = Modifier.width(12.dp))
            Icon(Icons.Default.Add, contentDescription = "发布",
                tint = WeiboColors.Primary, modifier = Modifier.size(28.dp)
                    .clip(CircleShape).background(WeiboColors.Primary).padding(2.dp)
                    .clickable { navController.navigate("publish") },
                )
        }

        // Sub tabs (only for 推荐)
        if (selectedTopTab == 1) {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp)
            ) {
                subTabs.forEachIndexed { index, tab ->
                    Text(
                        text = tab,
                        fontSize = 14.sp,
                        color = if (index == selectedSubTab) WeiboColors.Primary else WeiboColors.TextSecondary,
                        fontWeight = if (index == selectedSubTab) FontWeight.Bold else FontWeight.Normal,
                        modifier = Modifier.clickable { selectedSubTab = index }.padding(horizontal = 12.dp, vertical = 8.dp)
                    )
                }
            }
        }

        Divider(color = WeiboColors.Divider)

        // Feed
        LazyColumn(modifier = Modifier.fillMaxSize()) {
            // User posts at top
            items(userPosts) { userPost ->
                UserPostCard(userPost)
                Divider(color = WeiboColors.Divider, thickness = 8.dp)
            }
            items(displayPosts) { post ->
                val author = users.find { it.id == post.userId }
                PostCard(post = post, author = author, db = db,
                    onClick = { navController.navigate("post/${post.id}") },
                    onUserClick = { navController.navigate("user/${post.userId}") },
                    onRepost = { navController.navigate("repost/${post.id}") },
                    onComment = { navController.navigate("post/${post.id}") }
                )
                Divider(color = WeiboColors.Divider, thickness = 8.dp)
            }
        }
    }
}

@Composable
fun UserPostCard(post: WeiboDatabase.UserPost) {
    Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(modifier = Modifier.size(40.dp).clip(CircleShape).background(WeiboColors.Primary),
                contentAlignment = Alignment.Center) {
                Text("我", color = Color.White, fontSize = 16.sp)
            }
            Spacer(modifier = Modifier.width(8.dp))
            Column {
                Text("我", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                Text(formatPostTime(post.createdAt), fontSize = 12.sp, color = WeiboColors.TextSecondary)
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
        Text(post.content, fontSize = 15.sp, color = WeiboColors.TextPrimary)
        if (post.topic != null) {
            Text(post.topic, fontSize = 14.sp, color = WeiboColors.Primary,
                modifier = Modifier.padding(top = 4.dp))
        }
    }
}

private fun parseColor(hex: String): Color = try { Color(android.graphics.Color.parseColor(hex)) } catch (e: Exception) { Color(0xFFE0E0E0) }

@Composable
fun PostCard(
    post: Post, author: User?, db: WeiboDatabase,
    onClick: () -> Unit, onUserClick: () -> Unit,
    onRepost: () -> Unit, onComment: () -> Unit
) {
    var isLiked by remember(WorldBus.version.collectAsState().value) { mutableStateOf(db.isLiked("post", post.id)) }
    val likeCount = db.effectiveLikeCount("post", post.id, post.likeCount)
    var isFollowed by remember(WorldBus.version.collectAsState().value) { mutableStateOf(author?.let { db.isFollowed(it.id) } ?: false) }

    Column(modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(16.dp)) {
        // Author row
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(modifier = Modifier.size(40.dp).clip(CircleShape)
                .background(parseColor(author?.avatarColor ?: "#E0E0E0")).clickable(onClick = onUserClick),
                contentAlignment = Alignment.Center) {
                Text(author?.nickname?.take(1) ?: "?", fontSize = 16.sp, color = Color.White)
            }
            Spacer(modifier = Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(author?.nickname ?: "未知用户", fontWeight = FontWeight.Bold, fontSize = 15.sp,
                        modifier = Modifier.clickable(onClick = onUserClick))
                    if (author?.isVerified == true) {
                        Spacer(modifier = Modifier.width(4.dp))
                        Icon(Icons.Default.Verified, contentDescription = "V", tint = WeiboColors.VerifiedOrange,
                            modifier = Modifier.size(16.dp))
                    }
                }
                Row {
                    Text(post.createdAt, fontSize = 12.sp, color = WeiboColors.TextSecondary)
                    Text(" 来自 ${post.source}", fontSize = 12.sp, color = WeiboColors.TextSecondary)
                }
            }
            TextButton(onClick = {
                author?.let {
                    if (isFollowed) { db.removeFollow(it.id); isFollowed = false }
                    else { db.addFollow(it.id); isFollowed = true }
                }
            }) {
                Text(if (isFollowed) "已关注" else "+关注",
                    color = if (isFollowed) WeiboColors.TextSecondary else WeiboColors.Primary,
                    fontSize = 13.sp)
            }
        }

        // Content
        Spacer(modifier = Modifier.height(8.dp))
        Text(post.content, fontSize = 15.sp, color = WeiboColors.TextPrimary,
            maxLines = 6, overflow = TextOverflow.Ellipsis)

        // Action bar
        Spacer(modifier = Modifier.height(12.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceAround) {
            Row(modifier = Modifier.clickable(onClick = onRepost), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Repeat, contentDescription = "转发", tint = WeiboColors.TextSecondary,
                    modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(4.dp))
                Text(SeedLoader.formatCount(db.effectiveRepostCount(post.id, post.repostCount).toLong()), fontSize = 12.sp, color = WeiboColors.TextSecondary)
            }
            Row(modifier = Modifier.clickable(onClick = onComment), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.ChatBubbleOutline, contentDescription = "评论", tint = WeiboColors.TextSecondary,
                    modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(4.dp))
                Text(SeedLoader.formatCount(db.effectiveCommentCount(post.id, post.commentCount).toLong()), fontSize = 12.sp, color = WeiboColors.TextSecondary)
            }
            Row(modifier = Modifier.toggleable(value = isLiked, role = Role.Checkbox) {
                if (isLiked) { db.removeLike("post", post.id); isLiked = false }
                else { db.addLike("post", post.id); isLiked = true }
            }, verticalAlignment = Alignment.CenterVertically) {
                Icon(if (isLiked) Icons.Default.ThumbUp else Icons.Default.ThumbUpOffAlt,
                    contentDescription = if (isLiked) "已赞，点击取消点赞" else "未赞，点击点赞",
                    tint = if (isLiked) WeiboColors.LikeRed else WeiboColors.TextSecondary,
                    modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(4.dp))
                Text(SeedLoader.formatCount(likeCount.toLong()), fontSize = 12.sp,
                    color = if (isLiked) WeiboColors.LikeRed else WeiboColors.TextSecondary)
            }
        }
    }
}
