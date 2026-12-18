package com.phoneuse.mqq.ui.screens

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.ChatBubble
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.TextSnippet
import androidx.compose.material3.Divider
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import com.phoneuse.mqq.data.QQDatabase
import com.phoneuse.mqq.ui.theme.QQColors
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun CollectionsScreen(navController: NavController) {
    val context = LocalContext.current
    val db = remember { QQDatabase(context) }
    var collections by remember { mutableStateOf(db.getCollections()) }
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        "收藏",
                        fontWeight = FontWeight.Bold,
                        fontSize = 18.sp
                    )
                },
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "返回")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = QQColors.Background
                )
            )
        }
    ) { padding ->
        if (collections.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        Icons.Default.Star,
                        contentDescription = null,
                        tint = QQColors.TextSecondary,
                        modifier = Modifier.size(64.dp)
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        "暂无收藏内容",
                        color = QQColors.TextSecondary,
                        fontSize = 15.sp
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .background(QQColors.Surface)
            ) {
                items(collections, key = { it.id }) { item ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(QQColors.Background)
                            .combinedClickable(
                                onClick = {
                                    scope.launch {
                                        snackbarHostState.showSnackbar("收藏内容: ${item.content}")
                                    }
                                },
                                onLongClick = {
                                    scope.launch {
                                        val result = snackbarHostState.showSnackbar(
                                            message = "取消收藏",
                                            actionLabel = "确定"
                                        )
                                        if (result == SnackbarResult.ActionPerformed) {
                                            db.writableDatabase.delete(
                                                "user_collections",
                                                "id=?",
                                                arrayOf(item.id.toString())
                                            )
                                            collections = db.getCollections()
                                        }
                                    }
                                }
                            )
                            .padding(horizontal = 16.dp, vertical = 14.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val icon: ImageVector = when (item.targetType) {
                                "message" -> Icons.Default.ChatBubble
                                "link" -> Icons.Default.Link
                                "music" -> Icons.Default.MusicNote
                                else -> Icons.Default.TextSnippet
                            }
                            val typeLabel = when (item.targetType) {
                                "message" -> "聊天消息"
                                "link" -> "链接"
                                "music" -> "音乐"
                                "qzone_post" -> "说说"
                                else -> "内容"
                            }

                            Icon(
                                icon,
                                contentDescription = typeLabel,
                                tint = QQColors.Primary,
                                modifier = Modifier.size(36.dp)
                            )
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    item.content,
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.Normal,
                                    color = QQColors.TextPrimary,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Spacer(Modifier.height(4.dp))
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        typeLabel,
                                        fontSize = 12.sp,
                                        color = QQColors.TextSecondary
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        formatTimestamp(item.createdAt),
                                        fontSize = 12.sp,
                                        color = QQColors.TextSecondary
                                    )
                                }
                            }
                        }
                    }
                    Divider(
                        color = QQColors.Divider,
                        modifier = Modifier.padding(start = 64.dp)
                    )
                }
            }
        }
    }
}

private fun formatTimestamp(millis: String): String {
    return try {
        val time = millis.toLong()
        val sdf = SimpleDateFormat("MM-dd HH:mm", Locale.CHINA)
        sdf.format(Date(time))
    } catch (e: Exception) {
        millis
    }
}
