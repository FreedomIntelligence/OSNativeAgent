package com.phoneuse.mweibo.ui.screens

import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import android.widget.Toast
import com.phoneuse.mweibo.data.*
import com.phoneuse.mweibo.ui.theme.WeiboColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PostDetailScreen(navController: NavController, postId: Int) {
    val context = LocalContext.current
    val post = remember { SeedLoader.getPost(context, postId) }
    val author = remember { post?.let { SeedLoader.getUser(context, it.userId) } }
    val seedComments = remember { SeedLoader.getCommentsForPost(context, postId) }
    val users = remember { SeedLoader.getUsers(context) }
    val db = remember { WeiboDatabase(context) }

    var isLiked by remember(WorldBus.version.collectAsState().value) { mutableStateOf(db.isLiked("post", postId)) }
    var isCollected by remember(WorldBus.version.collectAsState().value) { mutableStateOf(db.isCollected(postId)) }
    var commentText by remember { mutableStateOf("") }
    var userComments by remember(WorldBus.version.collectAsState().value) { mutableStateOf(db.getCommentsForPost(postId)) }

    if (post == null) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("微博不存在")
        }
        return
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(modifier = Modifier.size(32.dp).clip(CircleShape).background(Color(0xFFE0E0E0)),
                            contentAlignment = Alignment.Center) {
                            Text(author?.nickname?.take(1) ?: "?", fontSize = 14.sp)
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(author?.nickname ?: "", fontSize = 16.sp)
                    }
                },
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    IconButton(onClick = {
                        val share = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(android.content.Intent.EXTRA_TEXT, post.content)
                        }
                        context.startActivity(android.content.Intent.createChooser(share, "分享微博"))
                        db.logEvent("share_sheet_opened", "post", postId, null)
                    }) {
                        Icon(Icons.Default.Share, contentDescription = "分享")
                    }
                }
            )
        },
        bottomBar = {
            Row(
                modifier = Modifier.fillMaxWidth().background(Color.White).padding(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = commentText,
                    onValueChange = { commentText = it },
                    placeholder = { Text("友善评论，文明发言", fontSize = 14.sp) },
                    modifier = Modifier.weight(1f).height(48.dp),
                    shape = RoundedCornerShape(24.dp),
                    singleLine = true
                )
                Spacer(modifier = Modifier.width(8.dp))
                Button(
                    onClick = {
                        if (commentText.isNotBlank()) {
                            db.addComment(postId, commentText.trim())
                            userComments = db.getCommentsForPost(postId)
                            commentText = ""
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = WeiboColors.Primary),
                    shape = RoundedCornerShape(24.dp)
                ) {
                    Text("评论")
                }
            }
        }
    ) { padding ->
        LazyColumn(modifier = Modifier.fillMaxSize().padding(padding)) {
            // Post content
            item {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(post.content, fontSize = 16.sp, lineHeight = 24.sp)
                    Spacer(modifier = Modifier.height(12.dp))
                    Text("${post.createdAt}  来自 ${post.source}", fontSize = 12.sp, color = WeiboColors.TextSecondary)
                }
            }

            // Action bar
            item {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceAround
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.clickable { navController.navigate("repost/${post.id}") }) {
                        Text("转发 ${db.effectiveRepostCount(post.id, post.repostCount)}", fontSize = 14.sp, color = WeiboColors.TextSecondary)
                    }
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("评论 ${db.effectiveCommentCount(post.id, post.commentCount)}", fontSize = 14.sp, fontWeight = FontWeight.Bold)
                    }
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("赞 ${db.effectiveLikeCount("post", post.id, post.likeCount)}", fontSize = 14.sp, color = WeiboColors.TextSecondary)
                    }
                }
                Divider(color = WeiboColors.Divider)
            }

            // Floating action buttons
            item {
                Row(modifier = Modifier.fillMaxWidth().padding(8.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                    IconButton(onClick = { navController.navigate("repost/${post.id}") }) {
                        Icon(Icons.Default.Repeat, contentDescription = "转发", tint = WeiboColors.TextSecondary)
                    }
                    IconToggleButton(checked = isCollected, onCheckedChange = {
                        if (isCollected) { db.removeCollection(postId); isCollected = false }
                        else { db.addCollection(postId); isCollected = true }
                    }) {
                        Icon(if (isCollected) Icons.Default.Star else Icons.Default.StarBorder,
                            contentDescription = if (isCollected) "已收藏，点击取消收藏" else "未收藏，点击收藏",
                            tint = if (isCollected) WeiboColors.Primary else WeiboColors.TextSecondary)
                    }
                    IconToggleButton(checked = isLiked, onCheckedChange = {
                        if (isLiked) { db.removeLike("post", postId); isLiked = false }
                        else { db.addLike("post", postId); isLiked = true }
                    }) {
                        Icon(if (isLiked) Icons.Default.ThumbUp else Icons.Default.ThumbUpOffAlt,
                            contentDescription = if (isLiked) "已赞，点击取消点赞" else "未赞，点击点赞",
                            tint = if (isLiked) WeiboColors.LikeRed else WeiboColors.TextSecondary)
                    }
                }
                Divider(color = WeiboColors.Divider)
            }

            // User comments
            items(userComments) { comment ->
                Row(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                    Box(modifier = Modifier.size(32.dp).clip(CircleShape).background(WeiboColors.Primary),
                        contentAlignment = Alignment.Center) {
                        Text("我", color = Color.White, fontSize = 12.sp)
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Column {
                        Text("我", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = WeiboColors.Primary)
                        Text(comment.content, fontSize = 15.sp)
                    }
                }
                Divider(color = WeiboColors.Divider)
            }

            // Seed comments
            items(seedComments) { comment ->
                val commenter = users.find { it.id == comment.userId }
                CommentItem(comment = comment, commenter = commenter, db = db)
                Divider(color = WeiboColors.Divider)
            }
        }
    }
}

@Composable
fun CommentItem(comment: Comment, commenter: User?, db: WeiboDatabase) {
    var isLiked by remember(WorldBus.version.collectAsState().value) { mutableStateOf(db.isLiked("comment", comment.id)) }
    val likeCount = db.effectiveLikeCount("comment", comment.id, comment.likeCount)

    Row(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
        Box(modifier = Modifier.size(32.dp).clip(CircleShape).background(Color(0xFFE0E0E0)),
            contentAlignment = Alignment.Center) {
            Text(commenter?.nickname?.take(1) ?: "?", fontSize = 12.sp)
        }
        Spacer(modifier = Modifier.width(8.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(commenter?.nickname ?: "用户", fontSize = 14.sp, fontWeight = FontWeight.Bold,
                    color = WeiboColors.Primary)
                if (commenter?.isVerified == true) {
                    Spacer(modifier = Modifier.width(4.dp))
                    Icon(Icons.Default.Verified, contentDescription = "V", tint = WeiboColors.VerifiedOrange,
                        modifier = Modifier.size(14.dp))
                }
            }
            Text(comment.content, fontSize = 15.sp, modifier = Modifier.padding(top = 4.dp))
            Row(modifier = Modifier.padding(top = 4.dp)) {
                Text("${comment.createdAt}  来自${comment.ipLocation}", fontSize = 12.sp, color = WeiboColors.TextSecondary)
            }
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.toggleable(value = isLiked, role = Role.Checkbox) {
                if (isLiked) { db.removeLike("comment", comment.id); isLiked = false }
                else { db.addLike("comment", comment.id); isLiked = true }
            }) {
            Icon(if (isLiked) Icons.Default.ThumbUp else Icons.Default.ThumbUpOffAlt,
                contentDescription = if (isLiked) "已赞，点击取消点赞" else "未赞，点击点赞", modifier = Modifier.size(16.dp),
                tint = if (isLiked) WeiboColors.LikeRed else WeiboColors.TextSecondary)
            Text("$likeCount", fontSize = 11.sp, color = WeiboColors.TextSecondary)
        }
    }
}
