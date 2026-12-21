package com.phoneuse.mweibo.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.saveable.rememberSaveable
import com.phoneuse.mweibo.data.SeedLoader
import com.phoneuse.mweibo.data.WeiboDatabase
import com.phoneuse.mweibo.ui.theme.WeiboColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RepostScreen(navController: NavController, postId: Int) {
    val context = LocalContext.current
    val post = remember { SeedLoader.getPost(context, postId) }
    val author = remember { post?.let { SeedLoader.getUser(context, it.userId) } }
    val db = remember { WeiboDatabase(context) }
    var content by rememberSaveable { mutableStateOf("") }
    var showDiscardDialog by remember { mutableStateOf(false) }
    var saveError by remember { mutableStateOf<String?>(null) }
    val requestExit: () -> Unit = {
        if (content.isNotBlank()) showDiscardDialog = true else navController.popBackStack()
    }
    BackHandler(onBack = requestExit)

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("转发微博", fontSize = 16.sp) },
                navigationIcon = {
                    TextButton(onClick = requestExit) {
                        Text("取消", color = WeiboColors.TextSecondary)
                    }
                },
                actions = {
                    Button(
                        onClick = {
                            runCatching { db.addRepost(postId, content.ifBlank { "转发微博" }) }
                                .onSuccess {
                                    Toast.makeText(context, "转发成功", Toast.LENGTH_SHORT).show()
                                    navController.popBackStack()
                                }.onFailure {
                                    android.util.Log.e("WeiboRepost", "Repost was not saved", it)
                                    saveError = "转发失败，原微博可能已不可用。内容已保留，请重试或返回。"
                                }
                        },
                        enabled = post != null,
                        colors = ButtonDefaults.buttonColors(containerColor = WeiboColors.Primary)
                    ) {
                        Text("发送")
                    }
                }
            )
        }
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding).padding(16.dp)) {
            saveError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (post == null) Text("原微博已不可用", color = MaterialTheme.colorScheme.error)
            OutlinedTextField(
                value = content,
                onValueChange = { content = it },
                placeholder = { Text("说说分享心得...", fontSize = 16.sp) },
                modifier = Modifier.fillMaxWidth().height(120.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = Color.Transparent,
                    unfocusedBorderColor = Color.Transparent
                )
            )

            // Original post preview
            if (post != null) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFFF5F5F5)),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Row(modifier = Modifier.padding(12.dp)) {
                        Column {
                            Text("@${author?.nickname ?: "用户"}",
                                fontSize = 14.sp, color = WeiboColors.Primary)
                            Text(post.content, fontSize = 13.sp, maxLines = 3,
                                overflow = TextOverflow.Ellipsis, color = WeiboColors.TextSecondary)
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.weight(1f))

            Row(verticalAlignment = Alignment.CenterVertically) {
                Spacer(modifier = Modifier.weight(1f))
                Icon(Icons.Default.Public, contentDescription = null, tint = WeiboColors.TextSecondary, modifier = Modifier.size(16.dp))
                Text(" 公开转发", fontSize = 13.sp, color = WeiboColors.TextSecondary)
            }
        }
    }
    if (showDiscardDialog) DiscardPostDialog(
        onKeepEditing = { showDiscardDialog = false },
        onDiscard = { navController.popBackStack() },
    )
}
