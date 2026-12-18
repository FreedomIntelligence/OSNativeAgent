package com.phoneuse.mweibo.ui.screens

import androidx.compose.foundation.background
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
fun DMScreen(navController: NavController, userId: Int) {
    val context = LocalContext.current
    val user = remember { SeedLoader.getUser(context, userId) }
    val version by WorldBus.version.collectAsState()
    val db = remember { WeiboDatabase(context) }
    var messageText by remember { mutableStateOf("") }
    val messages = remember(version, userId) { db.conversationMessages(userId) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(user?.nickname ?: "私信", fontSize = 16.sp) },
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    IconButton(onClick = { navController.navigate("user/$userId") }) {
                        Icon(Icons.Default.Person, contentDescription = "查看对方资料")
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
                    value = messageText,
                    onValueChange = { messageText = it },
                    placeholder = { Text("发送消息...", fontSize = 14.sp) },
                    modifier = Modifier.weight(1f).height(48.dp),
                    shape = RoundedCornerShape(24.dp),
                    singleLine = true
                )
                Spacer(modifier = Modifier.width(8.dp))
                Button(
                    onClick = {
                        if (messageText.isNotBlank()) {
                            db.addMessage(userId, messageText.trim())
                            messageText = ""
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = WeiboColors.Primary),
                    shape = RoundedCornerShape(24.dp)
                ) {
                    Text("发送")
                }
            }
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(messages, key = { it.id }) { msg ->
                if (msg.fromMe) MyMessageBubble(msg.content)
                else OtherMessageBubble(msg.content, user?.nickname?.take(1) ?: "?")
            }
        }
    }
}

@Composable
fun MyMessageBubble(content: String) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        Card(
            colors = CardDefaults.cardColors(containerColor = WeiboColors.Primary),
            shape = RoundedCornerShape(16.dp, 4.dp, 16.dp, 16.dp),
            modifier = Modifier.widthIn(max = 280.dp)
        ) {
            Text(content, color = Color.White, fontSize = 15.sp,
                modifier = Modifier.padding(12.dp))
        }
        Spacer(modifier = Modifier.width(8.dp))
        Box(modifier = Modifier.size(36.dp).clip(CircleShape).background(WeiboColors.Primary),
            contentAlignment = Alignment.Center) {
            Text("我", color = Color.White, fontSize = 14.sp)
        }
    }
}

@Composable
fun OtherMessageBubble(content: String, initial: String) {
    Row(modifier = Modifier.fillMaxWidth()) {
        Box(modifier = Modifier.size(36.dp).clip(CircleShape).background(Color(0xFFE0E0E0)),
            contentAlignment = Alignment.Center) {
            Text(initial, fontSize = 14.sp)
        }
        Spacer(modifier = Modifier.width(8.dp))
        Card(
            colors = CardDefaults.cardColors(containerColor = Color(0xFFF5F5F5)),
            shape = RoundedCornerShape(4.dp, 16.dp, 16.dp, 16.dp),
            modifier = Modifier.widthIn(max = 280.dp)
        ) {
            Text(content, fontSize = 15.sp, modifier = Modifier.padding(12.dp))
        }
    }
}
