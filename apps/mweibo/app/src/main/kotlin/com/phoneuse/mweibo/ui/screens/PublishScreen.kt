package com.phoneuse.mweibo.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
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
fun PublishScreen(navController: NavController) {
    val context = LocalContext.current
    val db = remember { WeiboDatabase(context) }
    val topics = remember { SeedLoader.getTopics(context) }
    var content by rememberSaveable { mutableStateOf("") }
    var selectedTopic by rememberSaveable { mutableStateOf<String?>(null) }
    var showTopicDialog by remember { mutableStateOf(false) }
    var showDiscardDialog by remember { mutableStateOf(false) }
    var saveError by remember { mutableStateOf<String?>(null) }
    val requestExit: () -> Unit = {
        if (content.isNotBlank() || selectedTopic != null) showDiscardDialog = true
        else navController.popBackStack()
    }
    BackHandler(onBack = requestExit)

    Scaffold(
        topBar = {
            TopAppBar(
                title = { },
                navigationIcon = {
                    TextButton(onClick = requestExit) {
                        Text("取消", color = WeiboColors.TextSecondary)
                    }
                },
                actions = {
                    Button(
                        onClick = {
                            if (content.isNotBlank()) {
                                val fullContent = if (selectedTopic != null) "$content #${selectedTopic}#" else content
                                runCatching { db.addPost(fullContent, selectedTopic) }
                                    .onSuccess {
                                        Toast.makeText(context, "发布成功", Toast.LENGTH_SHORT).show()
                                        navController.popBackStack()
                                    }.onFailure {
                                        android.util.Log.e("WeiboPublish", "Post was not saved", it)
                                        saveError = "发送失败，内容已保留，请重试。"
                                    }
                            }
                        },
                        enabled = content.isNotBlank(),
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
            OutlinedTextField(
                value = content,
                onValueChange = { content = it },
                placeholder = { Text("分享新鲜事...", fontSize = 16.sp) },
                modifier = Modifier.fillMaxWidth().weight(1f),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = Color.Transparent,
                    unfocusedBorderColor = Color.Transparent
                )
            )

            // Selected topic
            if (selectedTopic != null) {
                Card(
                    modifier = Modifier.padding(vertical = 8.dp),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFFFFF3E0)),
                    shape = RoundedCornerShape(16.dp)
                ) {
                    Row(modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text("#${selectedTopic}#", color = WeiboColors.Primary, fontSize = 14.sp)
                        Spacer(modifier = Modifier.width(4.dp))
                        Icon(Icons.Default.Close, contentDescription = "移除",
                            modifier = Modifier.size(16.dp).clickable { selectedTopic = null },
                            tint = WeiboColors.TextSecondary)
                    }
                }
            }

            // Topic suggestions
            Text("选择话题", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = WeiboColors.TextSecondary)
            LazyRow(modifier = Modifier.padding(vertical = 8.dp)) {
                items(topics) { topic ->
                    FilterChip(
                        onClick = { selectedTopic = topic.name },
                        selected = selectedTopic == topic.name,
                        label = { Text("#${topic.name}#", fontSize = 13.sp) },
                        modifier = Modifier.padding(end = 8.dp)
                    )
                }
            }

            Divider(color = WeiboColors.Divider)

            // Only expose actions that the text composer actually supports.
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = { showTopicDialog = true }) {
                    Icon(Icons.Default.Tag, contentDescription = null)
                    Text("话题")
                }
                Spacer(modifier = Modifier.weight(1f))
                Icon(Icons.Default.Public, contentDescription = null, tint = WeiboColors.TextSecondary, modifier = Modifier.size(16.dp))
                Text(" 公开发布", fontSize = 13.sp, color = WeiboColors.TextSecondary)
            }
        }
    }

    if (showTopicDialog) {
        AlertDialog(
            onDismissRequest = { showTopicDialog = false },
            title = { Text("选择话题") },
            text = {
                Column {
                    topics.forEach { topic ->
                        TextButton(onClick = { selectedTopic = topic.name; showTopicDialog = false }) {
                            Text("#${topic.name}#  ${SeedLoader.formatCount(topic.discussionCount)}讨论")
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showTopicDialog = false }) { Text("取消") }
            }
        )
    }

    if (showDiscardDialog) DiscardPostDialog(
        onKeepEditing = { showDiscardDialog = false },
        onDiscard = { navController.popBackStack() },
    )
}
