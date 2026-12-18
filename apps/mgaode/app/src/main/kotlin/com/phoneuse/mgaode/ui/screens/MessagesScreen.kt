package com.phoneuse.mgaode.ui.screens

import androidx.compose.foundation.*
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import com.phoneuse.mgaode.data.GaodeDatabase
import com.phoneuse.mgaode.data.Message
import com.phoneuse.mgaode.data.SeedLoader
import com.phoneuse.mgaode.data.WorldBus

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MessagesScreen(navController: NavController) {
    val context = LocalContext.current
    val db = remember { GaodeDatabase(context) }
    // DMW C1: re-read the baseline from sqlite when RESET bumps WorldBus.
    val worldVersion by WorldBus.version.collectAsState()
    val messages = remember(worldVersion) { SeedLoader.getMessages(context) }

    Column(modifier = Modifier.fillMaxSize().background(Color(0xFFF5F5F5))) {
        TopAppBar(
            title = { Text("消息") },
            navigationIcon = {
                IconButton(onClick = { navController.popBackStack() }) {
                    Icon(Icons.Default.ArrowBack, "返回")
                }
            }
        )

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(1.dp)
        ) {
            items(messages) { msg ->
                MessageItem(msg, onClick = {
                    db.logEvent("read_message", "message", msg.id, msg.title)
                })
            }
        }
    }
}

@Composable
private fun MessageItem(msg: Message, onClick: () -> Unit) {
    Surface(
        color = Color.White,
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.Top
        ) {
            Surface(
                shape = CircleShape,
                color = when (msg.type) {
                    "traffic" -> Color(0xFFFFF3E0)
                    "navigation" -> Color(0xFFE3F2FD)
                    "taxi" -> Color(0xFFE8F5E9)
                    "weather" -> Color(0xFFE1F5FE)
                    "hotel" -> Color(0xFFF3E5F5)
                    "violation" -> Color(0xFFFFEBEE)
                    else -> Color(0xFFF5F5F5)
                },
                modifier = Modifier.size(40.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        when (msg.type) {
                            "traffic" -> Icons.Default.Traffic
                            "navigation" -> Icons.Default.Navigation
                            "taxi" -> Icons.Default.LocalTaxi
                            "weather" -> Icons.Default.Cloud
                            "hotel" -> Icons.Default.Hotel
                            "violation" -> Icons.Default.Warning
                            else -> Icons.Default.Notifications
                        },
                        null,
                        tint = when (msg.type) {
                            "traffic" -> Color(0xFFFF9800)
                            "navigation" -> Color(0xFF2196F3)
                            "taxi" -> Color(0xFF4CAF50)
                            "weather" -> Color(0xFF03A9F4)
                            "hotel" -> Color(0xFF9C27B0)
                            "violation" -> Color(0xFFF44336)
                            else -> Color(0xFF607D8B)
                        },
                        modifier = Modifier.size(22.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(msg.title, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                    Text(msg.time, fontSize = 11.sp, color = Color(0xFFBBBBBB))
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    msg.content,
                    fontSize = 13.sp,
                    color = Color(0xFF666666),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (!msg.read) {
                Spacer(modifier = Modifier.width(8.dp))
                Surface(
                    shape = CircleShape,
                    color = Color(0xFFE53935),
                    modifier = Modifier.size(8.dp).align(Alignment.Top)
                ) {}
            }
        }
    }
}
