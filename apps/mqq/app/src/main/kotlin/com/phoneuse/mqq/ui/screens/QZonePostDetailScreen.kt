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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.ChatBubbleOutline
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.ThumbUp
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Divider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import com.phoneuse.mqq.data.QQDatabase
import com.phoneuse.mqq.data.SeedLoader
import com.phoneuse.mqq.ui.theme.QQColors

data class DisplayComment(
    val userName: String,
    val content: String,
    val time: String
)

@Composable
fun QZonePostDetailScreen(navController: NavController, postId: Int) {
    val context = LocalContext.current
    val post = remember { SeedLoader.getQZonePost(context, postId) }
    val seedComments = remember { SeedLoader.getQZoneComments(context, postId) }
    val db = remember { QQDatabase(context) }
    val currentUser = remember { SeedLoader.getCurrentUser(context) }

    // Load DB user comments
    val dbComments = remember { db.getComments("qzone_post", postId) }

    // Combine seed comments + DB comments into a single display list
    val allComments = remember {
        mutableStateListOf<DisplayComment>().apply {
            seedComments.forEach { c ->
                add(DisplayComment(c.userName, c.content, c.time))
            }
            dbComments.forEach { c ->
                add(DisplayComment(currentUser.nickname, c.content, "刚刚"))
            }
        }
    }

    val seedCommentSize = seedComments.size

    var commentInput by remember { mutableStateOf("") }
    val isAlreadyLiked = remember { db.isLiked("qzone_post", postId) }
    var liked by remember { mutableStateOf(isAlreadyLiked) }
    var likeCount by remember { mutableStateOf((post?.likeCount ?: 0) + if (isAlreadyLiked) 1 else 0) }
    var collected by remember { mutableStateOf(false) }

    if (post == null) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(16.dp)
        ) {
            IconButton(onClick = { navController.popBackStack() }) {
                Icon(Icons.Default.ArrowBack, contentDescription = "返回")
            }
            Text("说说未找到", modifier = Modifier.padding(16.dp))
        }
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.White)
            .imePadding()
    ) {
        // Top bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = { navController.popBackStack() }) {
                Icon(Icons.Default.ArrowBack, contentDescription = "返回", tint = QQColors.TextPrimary)
            }
            Text(
                "说说详情",
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold,
                color = QQColors.TextPrimary
            )
        }
        Divider(color = QQColors.Divider)

        // Scrollable content
        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            // Post content
            item {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp)
                ) {
                    // Avatar + username + time
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(44.dp)
                                .clip(CircleShape)
                                .background(QQColors.Primary.copy(alpha = 0.15f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(post.userName.take(1), fontSize = 20.sp, color = QQColors.Primary)
                        }
                        Spacer(Modifier.width(10.dp))
                        Column {
                            Text(
                                post.userName,
                                fontSize = 16.sp,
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

                    Spacer(Modifier.height(12.dp))

                    // Full content
                    Text(
                        post.content,
                        fontSize = 16.sp,
                        color = QQColors.TextPrimary,
                        lineHeight = 24.sp
                    )

                    // Image description
                    if (post.imageDesc.isNotBlank()) {
                        Spacer(Modifier.height(10.dp))
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(200.dp)
                                .background(QQColors.Surface, RoundedCornerShape(8.dp)),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                "[${post.imageDesc}]",
                                color = QQColors.TextSecondary,
                                fontSize = 14.sp
                            )
                        }
                    }

                    Spacer(Modifier.height(16.dp))

                    // Like / comment / share counts
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.clickable {
                                if (liked) {
                                    db.removeLike("qzone_post", post.id)
                                    liked = false
                                    likeCount--
                                } else {
                                    db.addLike("qzone_post", post.id, post.userName)
                                    liked = true
                                    likeCount++
                                }
                            }
                        ) {
                            Icon(
                                Icons.Default.ThumbUp,
                                contentDescription = "赞",
                                tint = if (liked) QQColors.Primary else QQColors.TextSecondary,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(
                                "$likeCount",
                                fontSize = 14.sp,
                                color = if (liked) QQColors.Primary else QQColors.TextSecondary
                            )
                        }

                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                Icons.Default.ChatBubbleOutline,
                                contentDescription = "评论",
                                tint = QQColors.TextSecondary,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(
                                "${post.commentCount + (allComments.size - seedCommentSize)}",
                                fontSize = 14.sp,
                                color = QQColors.TextSecondary
                            )
                        }

                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                Icons.Default.Share,
                                contentDescription = "分享",
                                tint = QQColors.TextSecondary,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(
                                "${post.shareCount}",
                                fontSize = 14.sp,
                                color = QQColors.TextSecondary
                            )
                        }

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.clickable {
                                collected = !collected
                                if (collected) {
                                    db.addCollection("qzone_post", post.id, post.content.take(50))
                                }
                            }
                        ) {
                            Text(
                                text = if (collected) "\u2B50" else "\u2606",
                                fontSize = 18.sp,
                                color = if (collected) Color(0xFFFFB300) else QQColors.TextSecondary
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(
                                if (collected) "已收藏" else "收藏",
                                fontSize = 14.sp,
                                color = if (collected) Color(0xFFFFB300) else QQColors.TextSecondary
                            )
                        }
                    }
                }

                Divider(color = QQColors.Divider, thickness = 8.dp)
            }

            // Comments header
            item {
                Text(
                    "评论 (${post.commentCount + (allComments.size - seedCommentSize)})",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    color = QQColors.TextPrimary,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
                )
            }

            // Comments list
            if (allComments.isEmpty()) {
                item {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(32.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("暂无评论", color = QQColors.TextSecondary, fontSize = 14.sp)
                    }
                }
            } else {
                items(allComments.toList()) { comment ->
                    CommentItem(comment)
                }
            }

            item { Spacer(Modifier.height(16.dp)) }
        }

        // Comment input bar at bottom
        Divider(color = QQColors.Divider)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color.White)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(40.dp)
                    .background(QQColors.SearchBarBg, RoundedCornerShape(20.dp))
                    .padding(horizontal = 14.dp),
                contentAlignment = Alignment.CenterStart
            ) {
                BasicTextField(
                    value = commentInput,
                    onValueChange = { commentInput = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(
                        onSend = {
                            if (commentInput.isNotBlank()) {
                                db.addComment("qzone_post", postId, commentInput.trim())
                                allComments.add(
                                    DisplayComment(
                                        userName = currentUser.nickname,
                                        content = commentInput.trim(),
                                        time = "刚刚"
                                    )
                                )
                                commentInput = ""
                            }
                        }
                    ),
                    decorationBox = { innerTextField ->
                        if (commentInput.isEmpty()) {
                            Text(
                                "说点什么吧...",
                                color = QQColors.TextSecondary,
                                fontSize = 14.sp
                            )
                        }
                        innerTextField()
                    }
                )
            }
            Spacer(Modifier.width(8.dp))
            Button(
                onClick = {
                    if (commentInput.isNotBlank()) {
                        db.addComment("qzone_post", postId, commentInput.trim())
                        allComments.add(
                            DisplayComment(
                                userName = currentUser.nickname,
                                content = commentInput.trim(),
                                time = "刚刚"
                            )
                        )
                        commentInput = ""
                    }
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = QQColors.Primary,
                    disabledContainerColor = QQColors.Primary.copy(alpha = 0.4f)
                ),
                enabled = commentInput.isNotBlank(),
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier.height(40.dp)
            ) {
                Text("发送", fontSize = 14.sp, color = Color.White)
            }
        }
    }
}

@Composable
private fun CommentItem(comment: DisplayComment) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp)
    ) {
        Box(
            modifier = Modifier
                .size(32.dp)
                .clip(CircleShape)
                .background(QQColors.Surface),
            contentAlignment = Alignment.Center
        ) {
            Text(
                comment.userName.take(1),
                fontSize = 14.sp,
                color = QQColors.Primary,
                fontWeight = FontWeight.Bold
            )
        }
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                comment.userName,
                fontSize = 13.sp,
                color = QQColors.Primary,
                fontWeight = FontWeight.Medium
            )
            Spacer(Modifier.height(2.dp))
            Text(
                comment.content,
                fontSize = 14.sp,
                color = QQColors.TextPrimary,
                lineHeight = 20.sp
            )
            Spacer(Modifier.height(2.dp))
            Text(
                comment.time,
                fontSize = 11.sp,
                color = QQColors.TextSecondary
            )
        }
    }
    Divider(
        color = QQColors.Divider,
        modifier = Modifier.padding(start = 58.dp, end = 16.dp)
    )
}
