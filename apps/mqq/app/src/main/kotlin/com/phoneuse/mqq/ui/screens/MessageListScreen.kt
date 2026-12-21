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
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.NotificationsOff
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Divider
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import com.phoneuse.mqq.data.Conversation
import com.phoneuse.mqq.data.QQDatabase
import com.phoneuse.mqq.data.SeedLoader
import com.phoneuse.mqq.data.WorldBus
import com.phoneuse.mqq.ui.theme.QQColors

@Composable
fun MessageListScreen(navController: NavController) {
    val context = LocalContext.current
    // DMW C2 adaptation: conversations are re-read from sqlite when the world
    // changes (RESET/INJECT bumps WorldBus) or when the screen resumes.
    val worldVersion by WorldBus.version.collectAsState()
    val currentUser = remember { SeedLoader.getCurrentUser(context) }
    val db = remember { QQDatabase(context) }
    var showPlusMenu by remember { mutableStateOf(false) }

    // Refresh user conversations when returning to this screen
    var refreshKey by remember { mutableStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshKey++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val sortedConversations = remember(worldVersion, refreshKey) {
        val seedConversations = SeedLoader.getConversations(context)
        // Merge seed conversations + user-created conversations + message-based conversations
        val userConvs = db.getUserConversations().map { uc ->
            Conversation(
                id = -(uc.id.toInt()),  // negative IDs for user-created
                type = uc.type,
                name = uc.name,
                lastMessage = uc.lastMessage,
                time = "刚刚",
                unread = 0,
                avatarEmoji = uc.avatarEmoji,
                isPinned = false,
                isMuted = false
            )
        }

        // Find conversations from user_messages that aren't covered by seed or user_conversations
        val seedIds = seedConversations.map { it.id }.toSet()
        val userConvIds = userConvs.map { it.id }.toSet()
        val msgConvs = db.getMessageConversations()
            .filter { it.conversationId !in seedIds && it.conversationId !in userConvIds }
            .map { mc ->
                // For chat_new conversations (negative id = -contactId), look up contact info
                val contact = if (mc.conversationId < 0) {
                    SeedLoader.getContact(context, -mc.conversationId)
                } else null
                Conversation(
                    id = mc.conversationId,
                    type = "private",
                    name = contact?.nickname ?: mc.conversationName,
                    lastMessage = mc.lastMessage,
                    time = "刚刚",
                    unread = 0,
                    avatarEmoji = contact?.avatarEmoji ?: "\uD83D\uDC64",
                    isPinned = false,
                    isMuted = false,
                    contactId = if (contact != null) -mc.conversationId else 0
                )
            }

        // All origins share one timeline projection. Receipt order must not
        // replace a newer message, and a new private chat must not outrank pins.
        val createdAt = db.getUserConversations().associate { -it.id.toInt() to (it.createdAt.toLongOrNull() ?: 0L) }
        (seedConversations + userConvs + msgConvs).map { conv ->
            val latest = db.messageTimeline(conv.id).lastOrNull()
            val projected = if (latest != null && latest.createdAt > 0L) {
                conv.copy(lastMessage = latest.content, time = latest.time)
            } else conv
            val read = if (projected.unread > 0 && db.isConversationRead(conv.id)) {
                projected.copy(unread = 0)
            } else projected
            read to maxOf(latest?.createdAt ?: 0L, createdAt[conv.id] ?: 0L)
        }.sortedWith(compareByDescending<Pair<Conversation, Long>> { it.first.isPinned }
            .thenByDescending { it.second }).map { it.first }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.White)
    ) {
        // Top bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(QQColors.Primary)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // User avatar emoji - clickable to profile
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.3f))
                    .clickable { navController.navigate("my_profile") },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = currentUser.avatarEmoji,
                    fontSize = 20.sp
                )
            }

            Spacer(modifier = Modifier.width(8.dp))

            // Status text
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = currentUser.nickname,
                    color = Color.White,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "\u5728\u7ebf",
                    color = Color.White.copy(alpha = 0.8f),
                    fontSize = 12.sp
                )
            }

            // Search icon
            IconButton(onClick = { navController.navigate("search") }) {
                Icon(
                    imageVector = Icons.Default.Search,
                    contentDescription = "\u641c\u7d22",
                    tint = Color.White,
                    modifier = Modifier.size(24.dp)
                )
            }

            // Plus menu
            Box {
                IconButton(onClick = { showPlusMenu = true }) {
                    Icon(
                        imageVector = Icons.Default.Add,
                        contentDescription = "\u6dfb\u52a0",
                        tint = Color.White,
                        modifier = Modifier.size(24.dp)
                    )
                }
                DropdownMenu(
                    expanded = showPlusMenu,
                    onDismissRequest = { showPlusMenu = false }
                ) {
                    DropdownMenuItem(
                        text = { Text("\u521b\u5efa\u7fa4\u804a") },
                        onClick = {
                            showPlusMenu = false
                            navController.navigate("create_group")
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("\u52a0\u597d\u53cb/\u7fa4") },
                        onClick = {
                            showPlusMenu = false
                            navController.navigate("add_friend")
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("\u626b\u4e00\u626b") },
                        onClick = {
                            showPlusMenu = false
                            android.widget.Toast.makeText(context, "\u626b\u4e00\u626b\u529f\u80fd\u5f00\u53d1\u4e2d", android.widget.Toast.LENGTH_SHORT).show()
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("\u6536\u4ed8\u6b3e") },
                        onClick = {
                            showPlusMenu = false
                            android.widget.Toast.makeText(context, "\u6536\u4ed8\u6b3e\u529f\u80fd\u5f00\u53d1\u4e2d", android.widget.Toast.LENGTH_SHORT).show()
                        }
                    )
                }
            }
        }

        // Search bar
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(QQColors.SearchBarBg)
                .clickable { navController.navigate("search") }
                .padding(horizontal = 16.dp, vertical = 10.dp),
            contentAlignment = Alignment.CenterStart
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Default.Search,
                    contentDescription = null,
                    tint = QQColors.TextSecondary,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = "\u641c\u7d22",
                    color = QQColors.TextSecondary,
                    fontSize = 14.sp
                )
            }
        }

        // Conversation list
        LazyColumn(modifier = Modifier.fillMaxSize()) {
            items(sortedConversations, key = { it.id }) { conversation ->
                ConversationItem(
                    conversation = conversation,
                    onClick = { navController.navigate("chat/${conversation.id}") }
                )
            }
        }
    }
}

@Composable
private fun ConversationItem(
    conversation: Conversation,
    onClick: () -> Unit
) {
    val bgColor = if (conversation.isPinned) {
        Color(0xFFEDF6FF)
    } else {
        Color.White
    }

    val avatarBgColors = listOf(
        Color(0xFF4FC3F7), Color(0xFF81C784), Color(0xFFFFB74D),
        Color(0xFFE57373), Color(0xFF9575CD), Color(0xFF4DD0E1),
        Color(0xFFF06292), Color(0xFFAED581)
    )
    val avatarBg = avatarBgColors[(conversation.id.and(0x7FFFFFFF)) % avatarBgColors.size]

    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(bgColor)
                .clickable(onClick = onClick)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Avatar
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(avatarBg),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = conversation.avatarEmoji,
                    fontSize = 24.sp
                )
            }

            Spacer(modifier = Modifier.width(12.dp))

            // Name + last message
            Column(
                modifier = Modifier.weight(1f)
            ) {
                Text(
                    text = conversation.name,
                    color = QQColors.TextPrimary,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = conversation.lastMessage,
                    color = QQColors.TextSecondary,
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Spacer(modifier = Modifier.width(8.dp))

            // Time + unread badge + mute icon
            Column(
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.Center
            ) {
                Text(
                    text = conversation.time,
                    color = QQColors.TextSecondary,
                    fontSize = 11.sp
                )
                Spacer(modifier = Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (conversation.isMuted) {
                        Icon(
                            imageVector = Icons.Default.NotificationsOff,
                            contentDescription = "\u514d\u6253\u6270",
                            tint = QQColors.TextSecondary,
                            modifier = Modifier.size(14.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                    }
                    if (conversation.unread > 0) {
                        Box(
                            modifier = Modifier
                                .size(if (conversation.unread >= 10) 22.dp else 18.dp)
                                .clip(CircleShape)
                                .background(QQColors.UnreadBadge),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = if (conversation.unread > 99) "99+" else conversation.unread.toString(),
                                color = Color.White,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }
        }

        // Divider
        Divider(
            modifier = Modifier.padding(start = 76.dp),
            color = QQColors.Divider,
            thickness = 0.5.dp
        )
    }
}
