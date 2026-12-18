package com.phoneuse.mqq.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.ThumbUp
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.ThumbUp
import androidx.compose.material3.Divider
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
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
import com.phoneuse.mqq.data.QQDatabase
import com.phoneuse.mqq.data.QZonePost
import com.phoneuse.mqq.data.SeedLoader
import com.phoneuse.mqq.ui.theme.QQColors
import kotlinx.coroutines.launch

@Composable
fun DynamicsScreen(navController: NavController) {
    val context = LocalContext.current
    val db = remember { QQDatabase(context) }
    val seedPosts = remember { SeedLoader.getQZonePosts(context) }

    // Track liked state per post
    val likedPosts = remember {
        mutableStateListOf<Int>().apply {
            seedPosts.forEach { post ->
                if (db.isLiked("qzone_post", post.id)) add(post.id)
            }
        }
    }

    // Track like count adjustments
    val likeCountAdjust = remember { mutableStateOf(mapOf<Int, Int>()) }

    // User posts from DB
    var refreshKey by remember { mutableStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshKey++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val userPosts = remember(refreshKey) { db.getUserPosts() }

    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.White)
        ) {
            // Top bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(QQColors.Primary)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "\u52a8\u6001",
                    color = Color.White,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f)
                )
                IconButton(onClick = {
                    scope.launch { snackbarHostState.showSnackbar("\u6682\u65e0\u65b0\u901a\u77e5") }
                }) {
                    Icon(
                        imageVector = Icons.Default.Notifications,
                        contentDescription = "\u901a\u77e5",
                        tint = Color.White,
                        modifier = Modifier.size(24.dp)
                    )
                }
                IconButton(onClick = {
                    scope.launch { snackbarHostState.showSnackbar("\u8bbe\u7f6e\u529f\u80fd\u5f00\u53d1\u4e2d") }
                }) {
                    Icon(
                        imageVector = Icons.Default.Settings,
                        contentDescription = "\u8bbe\u7f6e",
                        tint = Color.White,
                        modifier = Modifier.size(24.dp)
                    )
                }
            }

            // "Share something new" bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFFF8F9FB))
                    .clickable { navController.navigate("publish_post") }
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(QQColors.Primary.copy(alpha = 0.1f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.Edit,
                        contentDescription = null,
                        tint = QQColors.Primary,
                        modifier = Modifier.size(18.dp)
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Text(
                    text = "\u5206\u4eab\u65b0\u9c9c\u4e8b...",
                    color = QQColors.TextSecondary,
                    fontSize = 15.sp
                )
            }

            Divider(color = QQColors.Divider, thickness = 0.5.dp)

            // Posts feed
            LazyColumn(modifier = Modifier.fillMaxSize()) {
                // User-published posts at top
                items(userPosts, key = { "user_${it.id}" }) { post ->
                    UserPostCard(
                        post = post,
                        currentUser = SeedLoader.getCurrentUser(context),
                        onClick = { scope.launch { snackbarHostState.showSnackbar("我的动态") } }
                    )
                }

                // Seed posts
                items(seedPosts, key = { "seed_${it.id}" }) { post ->
                    val isLiked = post.id in likedPosts
                    val adjust = likeCountAdjust.value[post.id] ?: 0
                    val displayLikeCount = post.likeCount + adjust
                    val userCommentCount = remember(refreshKey) { db.getCommentCount("qzone_post", post.id) }
                    val displayCommentCount = post.commentCount + userCommentCount

                    QZonePostCard(
                        post = post,
                        isLiked = isLiked,
                        displayLikeCount = displayLikeCount,
                        displayCommentCount = displayCommentCount,
                        onPostClick = { navController.navigate("qzone_post/${post.id}") },
                        onLikeClick = {
                            if (isLiked) {
                                db.removeLike("qzone_post", post.id)
                                likedPosts.remove(post.id)
                                likeCountAdjust.value = likeCountAdjust.value + (post.id to (adjust - 1))
                            } else {
                                db.addLike("qzone_post", post.id, post.userName)
                                likedPosts.add(post.id)
                                likeCountAdjust.value = likeCountAdjust.value + (post.id to (adjust + 1))
                            }
                        },
                        onCommentClick = { navController.navigate("qzone_post/${post.id}") },
                        onShareClick = {
                            db.logEvent("share", "qzone_post", post.id, post.content.take(50))
                            scope.launch { snackbarHostState.showSnackbar("\u5df2\u5206\u4eab") }
                        }
                    )
                }

                item { Spacer(modifier = Modifier.height(80.dp)) }
            }
        }

        // Floating action button
        FloatingActionButton(
            onClick = { navController.navigate("publish_post") },
            containerColor = QQColors.Primary,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(16.dp)
        ) {
            Icon(
                imageVector = Icons.Default.Edit,
                contentDescription = "\u53d1\u5e03\u52a8\u6001",
                tint = Color.White
            )
        }

        // Snackbar
        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier.align(Alignment.BottomCenter)
        )
    }
}

@Composable
private fun QZonePostCard(
    post: QZonePost,
    isLiked: Boolean,
    displayLikeCount: Int,
    displayCommentCount: Int = post.commentCount,
    onPostClick: () -> Unit,
    onLikeClick: () -> Unit,
    onCommentClick: () -> Unit,
    onShareClick: () -> Unit
) {
    val avatarBgColors = listOf(
        Color(0xFF4FC3F7), Color(0xFF81C784), Color(0xFFFFB74D),
        Color(0xFFE57373), Color(0xFF9575CD), Color(0xFF4DD0E1),
        Color(0xFFF06292), Color(0xFFAED581)
    )
    val avatarBg = avatarBgColors[post.userId % avatarBgColors.size]

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onPostClick)
    ) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            // Header: avatar + name + time
            Row(verticalAlignment = Alignment.CenterVertically) {
                val contacts = SeedLoader.getContacts(androidx.compose.ui.platform.LocalContext.current)
                val contact = contacts.find { it.id == post.userId }
                val emoji = contact?.avatarEmoji ?: "\ud83d\udc64"

                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(avatarBg),
                    contentAlignment = Alignment.Center
                ) {
                    Text(text = emoji, fontSize = 22.sp)
                }
                Spacer(modifier = Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = post.userName,
                        fontSize = 15.sp,
                        color = QQColors.Primary,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = post.time,
                        fontSize = 12.sp,
                        color = QQColors.TextSecondary
                    )
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            // Content
            Text(
                text = post.content,
                fontSize = 15.sp,
                color = QQColors.TextPrimary,
                maxLines = 5,
                overflow = TextOverflow.Ellipsis
            )

            // Image description placeholder
            if (post.imageDesc.isNotEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(180.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFFE8E8E8)),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = post.imageDesc,
                        fontSize = 13.sp,
                        color = QQColors.TextSecondary
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            // Action row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Like button
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(16.dp))
                        .clickable(onClick = onLikeClick)
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = if (isLiked) Icons.Filled.ThumbUp else Icons.Outlined.ThumbUp,
                        contentDescription = "\u70b9\u8d5e",
                        tint = if (isLiked) QQColors.Primary else QQColors.TextSecondary,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = if (displayLikeCount > 0) displayLikeCount.toString() else "\u8d5e",
                        fontSize = 13.sp,
                        color = if (isLiked) QQColors.Primary else QQColors.TextSecondary
                    )
                }

                // Comment button
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(16.dp))
                        .clickable(onClick = onCommentClick)
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Outlined.ChatBubbleOutline,
                        contentDescription = "\u8bc4\u8bba",
                        tint = QQColors.TextSecondary,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = if (displayCommentCount > 0) displayCommentCount.toString() else "\u8bc4\u8bba",
                        fontSize = 13.sp,
                        color = QQColors.TextSecondary
                    )
                }

                // Share button
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(16.dp))
                        .clickable(onClick = onShareClick)
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.Share,
                        contentDescription = "\u5206\u4eab",
                        tint = QQColors.TextSecondary,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = if (post.shareCount > 0) post.shareCount.toString() else "\u5206\u4eab",
                        fontSize = 13.sp,
                        color = QQColors.TextSecondary
                    )
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            // Comment input placeholder
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(QQColors.SearchBarBg)
                    .clickable(onClick = onCommentClick)
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            ) {
                Text(
                    text = "\u8bf4\u70b9\u4ec0\u4e48\u5427...",
                    fontSize = 13.sp,
                    color = QQColors.TextSecondary
                )
            }
        }

        Divider(color = QQColors.Divider, thickness = 6.dp)
    }
}

@Composable
private fun UserPostCard(
    post: QQDatabase.UserPost,
    currentUser: com.phoneuse.mqq.data.CurrentUser,
    onClick: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
    ) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(QQColors.Primary),
                    contentAlignment = Alignment.Center
                ) {
                    Text(text = currentUser.avatarEmoji, fontSize = 22.sp)
                }
                Spacer(modifier = Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = currentUser.nickname,
                        fontSize = 15.sp,
                        color = QQColors.Primary,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "\u521a\u521a",
                        fontSize = 12.sp,
                        color = QQColors.TextSecondary
                    )
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            Text(
                text = post.content,
                fontSize = 15.sp,
                color = QQColors.TextPrimary
            )

            if (!post.topic.isNullOrEmpty()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "#${post.topic}",
                    fontSize = 13.sp,
                    color = QQColors.Primary
                )
            }

            if (!post.location.isNullOrEmpty()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "\ud83d\udccd ${post.location}",
                    fontSize = 12.sp,
                    color = QQColors.TextSecondary
                )
            }
        }

        Divider(color = QQColors.Divider, thickness = 6.dp)
    }
}
