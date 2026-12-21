package com.phoneuse.mdidi.ui.screens

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import com.phoneuse.mdidi.data.SeedLoader
import com.phoneuse.mdidi.ui.theme.AppColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MessagesScreen(navController: NavController) {
    val context = LocalContext.current
    val messages = remember { SeedLoader.getMessages(context) }
    var selectedMessage by remember { mutableStateOf<com.phoneuse.mdidi.data.Message?>(null) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("消息") },
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.White)
            )
        }
    ) { padding ->
        LazyColumn(modifier = Modifier.padding(padding).fillMaxSize()) {
            items(messages) { message ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { selectedMessage = message }
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    val (icon, color) = when (message.type) {
                        "order" -> Icons.Filled.Receipt to AppColors.Green
                        "coupon" -> Icons.Filled.CardGiftcard to AppColors.Primary
                        "safety" -> Icons.Filled.Shield to Color(0xFF2196F3)
                        "rating" -> Icons.Filled.Star to Color(0xFFFFB300)
                        "promotion" -> Icons.Filled.Campaign to AppColors.Red
                        "bill" -> Icons.Filled.Description to AppColors.TextSecondary
                        "vip" -> Icons.Filled.Diamond to Color(0xFFFFD700)
                        else -> Icons.Filled.Notifications to AppColors.TextSecondary
                    }

                    Box(
                        modifier = Modifier.size(40.dp).clip(CircleShape).background(color.copy(alpha = 0.1f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(icon, contentDescription = null, tint = color, modifier = Modifier.size(22.dp))
                    }

                    Spacer(modifier = Modifier.width(12.dp))

                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(message.title, fontSize = 15.sp, fontWeight = FontWeight.Medium,
                                color = AppColors.TextPrimary, modifier = Modifier.weight(1f))
                            if (!message.isRead) {
                                Box(modifier = Modifier.size(8.dp).clip(CircleShape).background(AppColors.Red))
                            }
                        }
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(message.content, fontSize = 13.sp, color = AppColors.TextSecondary,
                            maxLines = 2)
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(message.date, fontSize = 11.sp, color = AppColors.TextSecondary)
                    }
                }
                Divider(color = AppColors.Divider, modifier = Modifier.padding(start = 68.dp))
            }
        }
    }

    // Message detail dialog
    selectedMessage?.let { msg ->
        AlertDialog(
            onDismissRequest = { selectedMessage = null },
            title = { Text(msg.title) },
            text = {
                Column {
                    Text(msg.content, fontSize = 14.sp, color = AppColors.TextPrimary)
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(msg.date, fontSize = 12.sp, color = AppColors.TextSecondary)
                }
            },
            confirmButton = {
                TextButton(onClick = { selectedMessage = null }) {
                    Text("确定", color = AppColors.Primary)
                }
            }
        )
    }
}
