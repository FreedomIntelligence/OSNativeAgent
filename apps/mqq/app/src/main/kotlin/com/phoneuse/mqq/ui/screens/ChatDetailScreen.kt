package com.phoneuse.mqq.ui.screens

import android.widget.Toast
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.EmojiEmotions
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material3.Divider
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import com.phoneuse.mqq.data.Conversation
import com.phoneuse.mqq.data.Message
import com.phoneuse.mqq.data.QQDatabase
import com.phoneuse.mqq.data.SeedLoader
import com.phoneuse.mqq.data.WorldBus
import com.phoneuse.mqq.ui.theme.QQColors

private data class DisplayMessage(
    val id: Int,
    val senderId: Int,
    val senderName: String,
    val content: String,
    val time: String,
    val isSelf: Boolean,
    val avatarEmoji: String
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatDetailScreen(navController: NavController, conversationId: Int) {
    val context = LocalContext.current
    val db = remember { QQDatabase(context) }
    val worldVersion by WorldBus.version.collectAsState()
    val conversation = remember(worldVersion) {
        SeedLoader.getConversations(context).find { it.id == conversationId }
    }
    // For user-created conversations (negative IDs), look up from DB
    val userConv = remember(worldVersion, conversationId) {
        if (conversationId < 0) db.getUserConversations().find { it.id == (-conversationId).toLong() } else null
    }
    // For chat_new: look up the contact to get their name/emoji
    val chatNewContact = remember(worldVersion, conversationId) {
        if (conversationId < 0 && userConv == null) SeedLoader.getContact(context, -conversationId) else null
    }
    val isGroupChat = conversation?.type == "group" || userConv?.type == "group"
    val isSystemChat = conversation?.type == "system"

    val displayMessages = remember { mutableStateListOf<DisplayMessage>() }
    LaunchedEffect(worldVersion, conversationId) {
        val contacts = SeedLoader.getContacts(context)
        val currentUser = SeedLoader.getCurrentUser(context)
        displayMessages.clear()
        db.messageTimeline(conversationId).forEachIndexed { index, msg ->
            displayMessages.add(DisplayMessage(index, msg.senderId, msg.senderName, msg.content,
                msg.time, msg.isSelf, if (msg.isSelf) currentUser.avatarEmoji else
                    contacts.find { it.id == msg.senderId }?.avatarEmoji ?: conversation?.avatarEmoji ?: "👤"))
        }
        db.markConversationRead(conversationId)
    }

    var inputText by rememberSaveable(conversationId) { mutableStateOf("") }
    var sendError by remember { mutableStateOf("") }
    val listState = rememberLazyListState()

    // Auto-scroll to bottom when messages change
    LaunchedEffect(displayMessages.size) {
        if (displayMessages.isNotEmpty()) {
            listState.animateScrollToItem(displayMessages.size - 1)
        }
    }

    val convName = conversation?.name ?: userConv?.name ?: chatNewContact?.nickname ?: "\u804a\u5929"

    fun sendCurrentMessage() {
        if (inputText.isBlank()) return
        try {
            db.sendMessage(conversationId, convName, inputText.trim())
            inputText = ""
            sendError = ""
        } catch (failure: Exception) {
            android.util.Log.w("QQ", "Message send failed", failure)
            sendError = "消息未发送，内容已保留，请重试。"
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(QQColors.Surface)
            .imePadding()
    ) {
        // Top bar
        TopAppBar(
            title = {
                Column {
                    Text(
                        text = convName,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    )
                    if (isGroupChat) {
                        val group = SeedLoader.getGroups(context).find { it.id == conversation?.groupId }
                        if (group != null) {
                            Text(
                                text = "(${group.memberCount})",
                                fontSize = 12.sp,
                                color = Color.White.copy(alpha = 0.7f)
                            )
                        }
                    }
                }
            },
            navigationIcon = {
                IconButton(onClick = { navController.popBackStack() }) {
                    Icon(
                        imageVector = Icons.Default.ArrowBack,
                        contentDescription = "\u8fd4\u56de",
                        tint = Color.White
                    )
                }
            },
            actions = {
                IconButton(onClick = {
                    if (isSystemChat) {
                        Toast.makeText(context, "文件传输助手", Toast.LENGTH_SHORT).show()
                    } else if (isGroupChat && conversation != null) {
                        navController.navigate("group_info/${conversation.groupId}")
                    } else if (conversation != null) {
                        navController.navigate("friend_profile/${conversation.contactId}")
                    }
                }) {
                    Icon(
                        imageVector = Icons.Default.Menu,
                        contentDescription = "\u83dc\u5355",
                        tint = Color.White
                    )
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(
                containerColor = QQColors.Primary
            )
        )

        // Message list
        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item { Spacer(modifier = Modifier.height(8.dp)) }
            items(displayMessages.toList()) { msg ->
                MessageBubble(
                    message = msg,
                    isGroupChat = isGroupChat
                )
            }
            item { Spacer(modifier = Modifier.height(8.dp)) }
        }

        // Bottom toolbar icons
        Divider(color = QQColors.Divider, thickness = 0.5.dp)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color.White)
                .padding(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = { Toast.makeText(context, "\u8bed\u97f3\u6d88\u606f\u529f\u80fd\u5f00\u53d1\u4e2d", Toast.LENGTH_SHORT).show() }) {
                Icon(Icons.Default.Mic, contentDescription = "\u8bed\u97f3", tint = QQColors.TextSecondary, modifier = Modifier.size(22.dp))
            }
            IconButton(onClick = { Toast.makeText(context, "\u56fe\u7247\u53d1\u9001\u529f\u80fd\u5f00\u53d1\u4e2d", Toast.LENGTH_SHORT).show() }) {
                Icon(Icons.Default.Image, contentDescription = "\u56fe\u7247", tint = QQColors.TextSecondary, modifier = Modifier.size(22.dp))
            }
            IconButton(onClick = { Toast.makeText(context, "\u62cd\u7167\u529f\u80fd\u5f00\u53d1\u4e2d", Toast.LENGTH_SHORT).show() }) {
                Icon(Icons.Default.CameraAlt, contentDescription = "\u62cd\u7167", tint = QQColors.TextSecondary, modifier = Modifier.size(22.dp))
            }
            IconButton(onClick = { Toast.makeText(context, "AI\u529f\u80fd\u5f00\u53d1\u4e2d", Toast.LENGTH_SHORT).show() }) {
                Icon(Icons.Default.AutoAwesome, contentDescription = "\u9b54\u6cd5", tint = QQColors.TextSecondary, modifier = Modifier.size(22.dp))
            }
            IconButton(onClick = { Toast.makeText(context, "\u8868\u60c5\u529f\u80fd\u5f00\u53d1\u4e2d", Toast.LENGTH_SHORT).show() }) {
                Icon(Icons.Default.EmojiEmotions, contentDescription = "\u8868\u60c5", tint = QQColors.TextSecondary, modifier = Modifier.size(22.dp))
            }
            IconButton(onClick = { Toast.makeText(context, "\u66f4\u591a\u529f\u80fd", Toast.LENGTH_SHORT).show() }) {
                Icon(Icons.Default.Add, contentDescription = "\u66f4\u591a", tint = QQColors.TextSecondary, modifier = Modifier.size(22.dp))
            }
        }

        if (sendError.isNotEmpty()) {
            Text(sendError, color = Color(0xFFB3261E), fontSize = 12.sp,
                modifier = Modifier.fillMaxWidth().background(Color.White).padding(horizontal = 16.dp, vertical = 4.dp))
        }

        // Input bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color.White)
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextField(
                value = inputText,
                onValueChange = { inputText = it; sendError = "" },
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(20.dp)),
                placeholder = {
                    Text(
                        text = "\u8f93\u5165\u6d88\u606f...",
                        color = QQColors.TextSecondary,
                        fontSize = 14.sp
                    )
                },
                colors = TextFieldDefaults.textFieldColors(
                    containerColor = QQColors.SearchBarBg,
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent,
                    cursorColor = QQColors.Primary
                ),
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(
                    onSend = { sendCurrentMessage() }
                )
            )

            Spacer(modifier = Modifier.width(8.dp))

            // Send button
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(20.dp))
                    .background(
                        if (inputText.isNotBlank()) QQColors.Primary else QQColors.Primary.copy(alpha = 0.5f)
                    )
                    .clickable(enabled = inputText.isNotBlank()) { sendCurrentMessage() }
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "\u53d1\u9001",
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }
    }
}

@Composable
private fun MessageBubble(
    message: DisplayMessage,
    isGroupChat: Boolean
) {
    val avatarBgColors = listOf(
        Color(0xFF4FC3F7), Color(0xFF81C784), Color(0xFFFFB74D),
        Color(0xFFE57373), Color(0xFF9575CD), Color(0xFF4DD0E1),
        Color(0xFFF06292), Color(0xFFAED581)
    )
    val avatarBg = avatarBgColors[(message.senderId.hashCode().and(0x7FFFFFFF)) % avatarBgColors.size]

    if (message.isSelf) {
        // Self message - right aligned
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.Top
        ) {
            Column(
                horizontalAlignment = Alignment.End,
                modifier = Modifier.widthIn(max = 260.dp)
            ) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp, 4.dp, 12.dp, 12.dp))
                        .background(QQColors.ChatBubbleSelf)
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                ) {
                    Text(
                        text = message.content,
                        color = QQColors.TextPrimary,
                        fontSize = 15.sp
                    )
                }
                Text(
                    text = message.time,
                    color = QQColors.TextSecondary,
                    fontSize = 10.sp,
                    modifier = Modifier.padding(top = 2.dp, end = 4.dp)
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(Color(0xFF4FC3F7)),
                contentAlignment = Alignment.Center
            ) {
                Text(text = message.avatarEmoji, fontSize = 20.sp)
            }
        }
    } else {
        // Other message - left aligned
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Start,
            verticalAlignment = Alignment.Top
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(avatarBg),
                contentAlignment = Alignment.Center
            ) {
                Text(text = message.avatarEmoji, fontSize = 20.sp)
            }
            Spacer(modifier = Modifier.width(8.dp))
            Column(
                modifier = Modifier.widthIn(max = 260.dp)
            ) {
                if (isGroupChat) {
                    Text(
                        text = message.senderName,
                        color = QQColors.TextSecondary,
                        fontSize = 11.sp,
                        modifier = Modifier.padding(start = 4.dp, bottom = 2.dp)
                    )
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp, 12.dp, 12.dp, 12.dp))
                        .background(QQColors.ChatBubbleOther)
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                ) {
                    Text(
                        text = message.content,
                        color = QQColors.TextPrimary,
                        fontSize = 15.sp
                    )
                }
                Text(
                    text = message.time,
                    color = QQColors.TextSecondary,
                    fontSize = 10.sp,
                    modifier = Modifier.padding(top = 2.dp, start = 4.dp)
                )
            }
        }
    }
}
