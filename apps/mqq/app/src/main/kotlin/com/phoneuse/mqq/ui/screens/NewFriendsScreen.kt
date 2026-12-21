package com.phoneuse.mqq.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Divider
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import com.phoneuse.mqq.data.Contact
import com.phoneuse.mqq.data.QQDatabase
import com.phoneuse.mqq.data.SeedLoader
import com.phoneuse.mqq.ui.theme.QQColors
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NewFriendsScreen(navController: NavController) {
    val context = LocalContext.current
    val db = remember { QQDatabase(context) }
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    // Get pending friend requests from DB
    val pendingRequests = remember {
        val cursor = db.readableDatabase.rawQuery(
            "SELECT id, target_id, target_name, message, status, created_at FROM user_friends WHERE status='pending' ORDER BY id DESC",
            null
        )
        val list = mutableListOf<PendingFriendRequest>()
        while (cursor.moveToNext()) {
            list.add(
                PendingFriendRequest(
                    id = cursor.getLong(0),
                    targetId = cursor.getInt(1),
                    targetName = cursor.getString(2),
                    message = cursor.getString(3),
                    status = cursor.getString(4),
                    createdAt = cursor.getString(5)
                )
            )
        }
        cursor.close()
        list
    }

    // Get all contacts and pick suggested ones (those not in friend groups or already requested)
    val allContacts = remember { SeedLoader.getContacts(context) }
    val friendGroups = remember { SeedLoader.getFriendGroups(context) }
    val existingFriendIds = remember {
        friendGroups.flatMap { it.contactIds }.toSet()
    }
    val requestedIds = remember {
        pendingRequests.map { it.targetId }.toSet()
    }
    // "Suggested contacts": contacts not yet in friend groups and not already requested
    // In practice all seed contacts are "friends", so we show some as "suggested" for demo
    val suggestedContacts = remember {
        allContacts.filter { contact ->
            contact.id > 20 && contact.id !in requestedIds
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        "新朋友",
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
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .background(QQColors.Surface)
        ) {
            // Pending friend requests section
            if (pendingRequests.isNotEmpty()) {
                item {
                    Text(
                        "好友验证",
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(QQColors.Surface)
                            .padding(start = 16.dp, top = 16.dp, bottom = 8.dp),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        color = QQColors.TextSecondary
                    )
                }

                items(pendingRequests) { request ->
                    val contact = allContacts.find { it.id == request.targetId }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(QQColors.Background)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    scope.launch {
                                        snackbarHostState.showSnackbar("好友请求: ${request.targetName}")
                                    }
                                }
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            // Avatar
                            Box(
                                modifier = Modifier
                                    .size(48.dp)
                                    .clip(CircleShape)
                                    .background(QQColors.Primary.copy(alpha = 0.15f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    contact?.avatarEmoji ?: "👤",
                                    fontSize = 24.sp
                                )
                            }
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    request.targetName,
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = QQColors.TextPrimary
                                )
                                if (!request.message.isNullOrEmpty()) {
                                    Text(
                                        request.message,
                                        fontSize = 13.sp,
                                        color = QQColors.TextSecondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            Text(
                                "等待验证",
                                fontSize = 13.sp,
                                color = QQColors.Primary
                            )
                        }
                        Divider(
                            color = QQColors.Divider,
                            modifier = Modifier.padding(start = 76.dp)
                        )
                    }
                }
            }

            // Suggested contacts ("可能认识的人") section
            item {
                Text(
                    "可能认识的人",
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(QQColors.Surface)
                        .padding(start = 16.dp, top = 16.dp, bottom = 8.dp),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    color = QQColors.TextSecondary
                )
            }

            if (suggestedContacts.isEmpty()) {
                item {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(QQColors.Background)
                            .padding(vertical = 40.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(
                                Icons.Default.PersonAdd,
                                contentDescription = null,
                                tint = QQColors.TextSecondary,
                                modifier = Modifier.size(48.dp)
                            )
                            Spacer(Modifier.height(8.dp))
                            Text(
                                "暂无推荐",
                                fontSize = 14.sp,
                                color = QQColors.TextSecondary
                            )
                        }
                    }
                }
            } else {
                items(suggestedContacts) { contact ->
                    SuggestedContactItem(
                        contact = contact,
                        mutualCount = computeMutualCount(contact, existingFriendIds),
                        onAddClick = {
                            navController.navigate("send_friend_request/${contact.id}")
                        }
                    )
                }
            }

            // Bottom padding
            item {
                Spacer(Modifier.height(16.dp))
            }
        }
    }
}

@Composable
private fun SuggestedContactItem(
    contact: Contact,
    mutualCount: Int,
    onAddClick: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(QQColors.Background)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Avatar
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(QQColors.Primary.copy(alpha = 0.15f)),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    contact.avatarEmoji,
                    fontSize = 24.sp
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    contact.nickname,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Medium,
                    color = QQColors.TextPrimary
                )
                Text(
                    if (mutualCount > 0) "${mutualCount}个共同好友" else contact.signature,
                    fontSize = 13.sp,
                    color = QQColors.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(Modifier.width(8.dp))
            Button(
                onClick = onAddClick,
                colors = ButtonDefaults.buttonColors(
                    containerColor = QQColors.Primary,
                    contentColor = Color.White
                ),
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier.height(34.dp)
            ) {
                Text(
                    "添加",
                    fontSize = 13.sp
                )
            }
        }
        Divider(
            color = QQColors.Divider,
            modifier = Modifier.padding(start = 76.dp)
        )
    }
}

private fun computeMutualCount(contact: Contact, existingFriendIds: Set<Int>): Int {
    // Simulate mutual friend count based on group overlap
    val groupContacts = mapOf(
        "同学" to listOf(1, 2, 3, 6, 7, 10, 23, 26, 29),
        "同事" to listOf(5, 11, 12, 13, 14, 27),
        "朋友" to listOf(8, 9, 15, 16, 17, 18, 19, 20, 24, 25, 28, 30),
        "家人" to listOf(4, 21, 22)
    )
    val contactGroup = contact.groupName
    val groupMembers = groupContacts[contactGroup] ?: emptyList()
    val mutualMembers = groupMembers.filter { it in existingFriendIds && it != contact.id }
    return mutualMembers.size.coerceAtMost(8)
}

private data class PendingFriendRequest(
    val id: Long,
    val targetId: Int,
    val targetName: String,
    val message: String?,
    val status: String,
    val createdAt: String
)
