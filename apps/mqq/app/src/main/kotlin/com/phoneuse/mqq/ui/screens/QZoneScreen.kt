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
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.ChatBubbleOutline
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.QrCode
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.ThumbUp
import androidx.compose.material3.Divider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import com.phoneuse.mqq.data.QQDatabase
import com.phoneuse.mqq.data.QZonePost
import com.phoneuse.mqq.data.SeedLoader
import com.phoneuse.mqq.ui.theme.QQColors

@Composable
fun QZoneScreen(navController: NavController, userId: Int) {
    val context = LocalContext.current
    val contact = remember { SeedLoader.getContact(context, userId) }
    val currentUser = remember { SeedLoader.getCurrentUser(context) }
    val allPosts = remember { SeedLoader.getQZonePosts(context) }
    val userPosts = remember { allPosts.filter { it.userId == userId } }
    val db = remember { QQDatabase(context) }

    // Determine display name and avatar
    val displayName = contact?.nickname ?: currentUser.nickname
    val displayAvatar = contact?.avatarEmoji ?: currentUser.avatarEmoji
    val visitorCount = if (contact != null) 520 else currentUser.visitorCount

    // Track liked posts locally
    val likedPosts = remember { mutableMapOf<Int, Boolean>() }

    // Tab state
    var selectedTab by remember { mutableStateOf(0) }
    val tabLabels = listOf("说说", "日志", "相册", "留言", "更多")

    Column(modifier = Modifier.fillMaxSize().background(QQColors.Surface)) {
        // Blue gradient header
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(200.dp)
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            Color(0xFF4A90D9),
                            Color(0xFF357ABD)
                        )
                    )
                )
        ) {
            // Top bar: back, notification, settings
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = { navController.popBackStack() }) {
                    Icon(Icons.Default.ArrowBack, contentDescription = "返回", tint = Color.White)
                }
                Spacer(Modifier.weight(1f))
                IconButton(onClick = { navController.navigate("search") }) {
                    Icon(Icons.Default.Notifications, contentDescription = "通知", tint = Color.White)
                }
                IconButton(onClick = { navController.navigate("search") }) {
                    Icon(Icons.Default.Settings, contentDescription = "设置", tint = Color.White)
                }
            }

            // User info at bottom of header
            Row(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(start = 16.dp, bottom = 16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(60.dp)
                        .clip(CircleShape)
                        .background(Color.White),
                    contentAlignment = Alignment.Center
                ) {
                    Text(displayAvatar, fontSize = 30.sp)
                }
                Spacer(Modifier.width(12.dp))
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            displayName,
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.White
                        )
                        Spacer(Modifier.width(8.dp))
                        Box(
                            modifier = Modifier
                                .background(Color(0xFFFF4500), RoundedCornerShape(4.dp))
                                .padding(horizontal = 6.dp, vertical = 1.dp)
                        ) {
                            Text("续费", fontSize = 10.sp, color = Color.White)
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "访客总量 $visitorCount",
                        fontSize = 13.sp,
                        color = Color.White.copy(alpha = 0.8f)
                    )
                }
            }
        }

        // Tab icons row: 说说 | 日志 | 相册 | 留言 | 更多
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color.White)
                .padding(vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            tabLabels.forEachIndexed { index, label ->
                QZoneTabItem(
                    label = label,
                    isSelected = selectedTab == index,
                    onClick = { selectedTab = index }
                )
            }
        }
        Divider(color = QQColors.Divider)

        when (selectedTab) {
            0 -> {
                // 说说 tab — original content
                // "分享新鲜事..." input bar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color.White)
                        .clickable {
                            navController.navigate("publish_post")
                        }
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(36.dp)
                            .background(QQColors.SearchBarBg, RoundedCornerShape(18.dp))
                            .padding(horizontal = 14.dp),
                        contentAlignment = Alignment.CenterStart
                    ) {
                        Text(
                            "分享新鲜事...",
                            color = QQColors.TextSecondary,
                            fontSize = 14.sp
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Icon(
                        Icons.Default.QrCode,
                        contentDescription = "QR",
                        tint = QQColors.TextSecondary,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(Modifier.width(12.dp))
                    Icon(
                        Icons.Default.Language,
                        contentDescription = "公开",
                        tint = QQColors.TextSecondary,
                        modifier = Modifier.size(22.dp)
                    )
                }
                Divider(color = QQColors.Divider)

                // Posts list
                if (userPosts.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(32.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("暂无动态", color = QQColors.TextSecondary, fontSize = 15.sp)
                    }
                } else {
                    LazyColumn(modifier = Modifier.fillMaxSize()) {
                        items(userPosts) { post ->
                            QZonePostItem(
                                post = post,
                                db = db,
                                isLiked = likedPosts[post.id] ?: db.isLiked("qzone_post", post.id),
                                onLikeToggle = { nowLiked ->
                                    likedPosts[post.id] = nowLiked
                                },
                                onCommentClick = {
                                    navController.navigate("qzone_post/${post.id}")
                                },
                                onShareClick = {
                                    val share = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                                        type = "text/plain"
                                        putExtra(android.content.Intent.EXTRA_TEXT, post.content)
                                    }
                                    context.startActivity(android.content.Intent.createChooser(share, "分享动态"))
                                    db.logEvent("share_sheet_opened", "qzone_post", post.id, null)
                                }
                            )
                        }
                        item { Spacer(Modifier.height(32.dp)) }
                    }
                }
            }
            1 -> {
                // 日志 tab
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(32.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("📝", fontSize = 48.sp)
                        Spacer(Modifier.height(12.dp))
                        Text("暂无日志", color = QQColors.TextSecondary, fontSize = 16.sp)
                        Spacer(Modifier.height(8.dp))
                        Text("记录生活点滴", color = QQColors.TextSecondary, fontSize = 13.sp)
                    }
                }
            }
            2 -> {
                // 相册 tab
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(32.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("📷", fontSize = 48.sp)
                        Spacer(Modifier.height(12.dp))
                        Text("暂无相册", color = QQColors.TextSecondary, fontSize = 16.sp)
                        Spacer(Modifier.height(8.dp))
                        Text("分享精彩瞬间", color = QQColors.TextSecondary, fontSize = 13.sp)
                    }
                }
            }
            3 -> {
                // 留言 tab
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(32.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("💬", fontSize = 48.sp)
                        Spacer(Modifier.height(12.dp))
                        Text("暂无留言", color = QQColors.TextSecondary, fontSize = 16.sp)
                        Spacer(Modifier.height(8.dp))
                        Text("给TA留个言吧", color = QQColors.TextSecondary, fontSize = 13.sp)
                    }
                }
            }
            else -> {
                // 更多 tab
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(32.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("🔮", fontSize = 48.sp)
                        Spacer(Modifier.height(12.dp))
                        Text("更多功能", color = QQColors.TextSecondary, fontSize = 16.sp)
                        Spacer(Modifier.height(8.dp))
                        Text("敬请期待", color = QQColors.TextSecondary, fontSize = 13.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun QZoneTabItem(label: String, isSelected: Boolean, onClick: () -> Unit) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp)
    ) {
        Text(
            label,
            fontSize = 14.sp,
            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
            color = if (isSelected) QQColors.Primary else QQColors.TextSecondary
        )
        if (isSelected) {
            Spacer(Modifier.height(4.dp))
            Box(
                modifier = Modifier
                    .width(20.dp)
                    .height(2.dp)
                    .background(QQColors.Primary, RoundedCornerShape(1.dp))
            )
        }
    }
}

@Composable
private fun QZonePostItem(
    post: QZonePost,
    db: QQDatabase,
    isLiked: Boolean,
    onLikeToggle: (Boolean) -> Unit,
    onCommentClick: () -> Unit,
    onShareClick: () -> Unit = {}
) {
    var liked by remember { mutableStateOf(isLiked) }
    var likeCount by remember { mutableStateOf(post.likeCount) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color.White)
            .padding(16.dp)
    ) {
        // Avatar + username + time
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(QQColors.Primary.copy(alpha = 0.15f)),
                contentAlignment = Alignment.Center
            ) {
                Text(post.userName.take(1), fontSize = 18.sp, color = QQColors.Primary)
            }
            Spacer(Modifier.width(10.dp))
            Column {
                Text(
                    post.userName,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    color = QQColors.Primary
                )
                Text(
                    post.time,
                    fontSize = 12.sp,
                    color = QQColors.TextSecondary
                )
            }
        }

        Spacer(Modifier.height(10.dp))

        // Content
        Text(
            post.content,
            fontSize = 15.sp,
            color = QQColors.TextPrimary
        )

        // Image description placeholder
        if (post.imageDesc.isNotBlank()) {
            Spacer(Modifier.height(8.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(160.dp)
                    .background(QQColors.Surface, RoundedCornerShape(8.dp)),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    "[${post.imageDesc}]",
                    color = QQColors.TextSecondary,
                    fontSize = 13.sp
                )
            }
        }

        Spacer(Modifier.height(12.dp))

        // Like / comment / share action row
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            // Like button
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.clickable {
                    if (liked) {
                        db.removeLike("qzone_post", post.id)
                        liked = false
                        likeCount--
                        onLikeToggle(false)
                    } else {
                        db.addLike("qzone_post", post.id, post.userName)
                        liked = true
                        likeCount++
                        onLikeToggle(true)
                    }
                }
            ) {
                Icon(
                    Icons.Default.ThumbUp,
                    contentDescription = "赞",
                    tint = if (liked) QQColors.Primary else QQColors.TextSecondary,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    "$likeCount",
                    fontSize = 13.sp,
                    color = if (liked) QQColors.Primary else QQColors.TextSecondary
                )
            }

            // Comment button
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.clickable(onClick = onCommentClick)
            ) {
                Icon(
                    Icons.Default.ChatBubbleOutline,
                    contentDescription = "评论",
                    tint = QQColors.TextSecondary,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    "${post.commentCount}",
                    fontSize = 13.sp,
                    color = QQColors.TextSecondary
                )
            }

            // Share button
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.clickable(onClick = onShareClick)
            ) {
                Icon(
                    Icons.Default.Share,
                    contentDescription = "分享",
                    tint = QQColors.TextSecondary,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    "${post.shareCount}",
                    fontSize = 13.sp,
                    color = QQColors.TextSecondary
                )
            }
        }

        Spacer(Modifier.height(8.dp))

        // Comment placeholder
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(32.dp)
                .background(QQColors.Surface, RoundedCornerShape(16.dp))
                .clickable(onClick = onCommentClick)
                .padding(horizontal = 12.dp),
            contentAlignment = Alignment.CenterStart
        ) {
            Text(
                "说点什么吧...",
                color = QQColors.TextSecondary,
                fontSize = 13.sp
            )
        }
    }
    Divider(color = QQColors.Divider, thickness = 8.dp)
}
