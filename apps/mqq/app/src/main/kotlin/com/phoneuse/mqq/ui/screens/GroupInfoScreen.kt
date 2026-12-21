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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Divider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import com.phoneuse.mqq.data.QQDatabase
import com.phoneuse.mqq.data.SeedLoader
import com.phoneuse.mqq.ui.theme.QQColors

@Composable
fun GroupInfoScreen(navController: NavController, groupId: Int) {
    val context = LocalContext.current
    val group = remember { SeedLoader.getGroup(context, groupId) }
    val allContacts = remember { SeedLoader.getContacts(context) }
    val db = remember { QQDatabase(context) }

    var muteNotifications by remember(groupId) { mutableStateOf(db.isGroupMuted(groupId)) }
    var pinChat by remember { mutableStateOf(false) }
    val scrollState = rememberScrollState()

    if (group == null) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            Text("群组不存在", color = QQColors.TextSecondary, fontSize = 16.sp)
        }
        return
    }

    // Pick some contacts as mock group members
    val groupMembers = remember {
        allContacts.shuffled().take(minOf(group.memberCount, allContacts.size))
    }
    val displayMembers = groupMembers.take(5)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(QQColors.Surface)
    ) {
        // Top bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color.White)
                .padding(horizontal = 4.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = { navController.popBackStack() }) {
                Icon(
                    imageVector = Icons.Default.ArrowBack,
                    contentDescription = "返回",
                    tint = QQColors.TextPrimary
                )
            }
            Text(
                text = group.name,
                fontSize = 17.sp,
                color = QQColors.TextPrimary,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Spacer(Modifier.width(48.dp))
        }

        Divider(color = QQColors.Divider, thickness = 0.5.dp)

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(scrollState)
        ) {
            // Group avatar + info
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color.White)
                    .padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(
                    modifier = Modifier
                        .size(72.dp)
                        .clip(CircleShape)
                        .background(QQColors.Surface),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = group.avatarEmoji,
                        fontSize = 36.sp
                    )
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    text = group.name,
                    fontSize = 18.sp,
                    color = QQColors.TextPrimary,
                    fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "(${group.memberCount}人)",
                    fontSize = 14.sp,
                    color = QQColors.TextSecondary
                )
            }

            Spacer(Modifier.height(10.dp))

            // Announcement section
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color.White)
                    .padding(16.dp)
            ) {
                Text(
                    text = "群公告",
                    fontSize = 15.sp,
                    color = QQColors.TextPrimary,
                    fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = group.announcement,
                    fontSize = 14.sp,
                    color = QQColors.TextSecondary,
                    lineHeight = 20.sp
                )
            }

            Spacer(Modifier.height(10.dp))

            // Group members section
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color.White)
                    .padding(16.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "群成员",
                        fontSize = 15.sp,
                        color = QQColors.TextPrimary,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(Modifier.weight(1f))
                    Text(
                        text = "查看全部成员 >",
                        fontSize = 13.sp,
                        color = QQColors.Primary,
                        modifier = Modifier.clickable {
                            Toast.makeText(context, "群成员列表 (${group.memberCount}人)", Toast.LENGTH_SHORT).show()
                        }
                    )
                }

                Spacer(Modifier.height(12.dp))

                // Member avatars row
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    displayMembers.forEach { member ->
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier.clickable {
                                Toast.makeText(context, member.nickname, Toast.LENGTH_SHORT).show()
                            }
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(44.dp)
                                    .clip(CircleShape)
                                    .background(QQColors.Surface),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = member.avatarEmoji,
                                    fontSize = 22.sp
                                )
                            }
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = member.nickname,
                                fontSize = 11.sp,
                                color = QQColors.TextSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))
                Divider(color = QQColors.Divider, thickness = 0.5.dp)
                Spacer(Modifier.height(8.dp))

                // Member list
                displayMembers.forEach { member ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                Toast.makeText(context, "查看 ${member.nickname} 的资料", Toast.LENGTH_SHORT).show()
                            }
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                                .background(QQColors.Surface),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(text = member.avatarEmoji, fontSize = 18.sp)
                        }
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = member.nickname,
                            fontSize = 14.sp,
                            color = QQColors.TextPrimary,
                            modifier = Modifier.weight(1f)
                        )
                        // Online status indicator
                        val statusColor = if (member.onlineStatus == "在线") QQColors.OnlineGreen else QQColors.TextSecondary
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(statusColor)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = member.onlineStatus,
                            fontSize = 12.sp,
                            color = QQColors.TextSecondary
                        )
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            // Settings section
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color.White)
            ) {
                // Mute notifications
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "群消息免打扰",
                        fontSize = 15.sp,
                        color = QQColors.TextPrimary,
                        modifier = Modifier.weight(1f)
                    )
                    Switch(
                        checked = muteNotifications,
                        onCheckedChange = { checked ->
                            db.setGroupMuted(groupId, checked)
                            muteNotifications = checked
                            db.logEvent(
                                eventType = "toggle_group_mute",
                                targetType = "group",
                                targetId = groupId,
                                payload = if (checked) "muted" else "unmuted"
                            )
                            val msg = if (checked) "已开启消息免打扰" else "已关闭消息免打扰"
                            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                        },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.White,
                            checkedTrackColor = QQColors.Primary,
                            uncheckedThumbColor = Color.White,
                            uncheckedTrackColor = QQColors.Divider
                        )
                    )
                }

                Divider(color = QQColors.Divider, thickness = 0.5.dp, modifier = Modifier.padding(start = 16.dp))

                // Pin chat
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "置顶聊天",
                        fontSize = 15.sp,
                        color = QQColors.TextPrimary,
                        modifier = Modifier.weight(1f)
                    )
                    Switch(
                        checked = pinChat,
                        onCheckedChange = { checked ->
                            pinChat = checked
                            db.logEvent(
                                eventType = "toggle_pin_chat",
                                targetType = "group",
                                targetId = groupId,
                                payload = if (checked) "pinned" else "unpinned"
                            )
                            val msg = if (checked) "已置顶聊天" else "已取消置顶"
                            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                        },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.White,
                            checkedTrackColor = QQColors.Primary,
                            uncheckedThumbColor = Color.White,
                            uncheckedTrackColor = QQColors.Divider
                        )
                    )
                }
            }

            Spacer(Modifier.height(10.dp))

            // Info rows
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color.White)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "群聊名称",
                        fontSize = 15.sp,
                        color = QQColors.TextPrimary
                    )
                    Spacer(Modifier.weight(1f))
                    Text(
                        text = group.name,
                        fontSize = 14.sp,
                        color = QQColors.TextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.width(4.dp))
                    Icon(
                        imageVector = Icons.Default.KeyboardArrowRight,
                        contentDescription = null,
                        tint = QQColors.TextSecondary,
                        modifier = Modifier.size(18.dp)
                    )
                }

                Divider(color = QQColors.Divider, thickness = 0.5.dp, modifier = Modifier.padding(start = 16.dp))

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "创建日期",
                        fontSize = 15.sp,
                        color = QQColors.TextPrimary
                    )
                    Spacer(Modifier.weight(1f))
                    Text(
                        text = group.createdDate.ifEmpty { "未知" },
                        fontSize = 14.sp,
                        color = QQColors.TextSecondary
                    )
                }
            }

            Spacer(Modifier.height(24.dp))

            // Bottom action buttons
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                // Send message button
                Button(
                    onClick = {
                        // Find existing conversation for this group, or create a new one
                        val conversations = SeedLoader.getConversations(context)
                        val conv = conversations.find { it.groupId == groupId }
                        if (conv != null) {
                            navController.navigate("chat/${conv.id}")
                        } else {
                            val convId = db.createConversation(
                                name = group.name,
                                type = "group",
                                avatarEmoji = group.avatarEmoji
                            )
                            navController.navigate("chat/${-convId.toInt()}")
                        }
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = QQColors.Primary
                    ),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(44.dp)
                ) {
                    Text(
                        text = "发消息",
                        fontSize = 15.sp,
                        color = Color.White,
                        fontWeight = FontWeight.Medium
                    )
                }

                // Leave group button
                OutlinedButton(
                    onClick = {
                        Toast.makeText(context, "暂不支持退出群聊，群成员关系未更改", Toast.LENGTH_SHORT).show()
                    },
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(44.dp)
                ) {
                    Text(
                        text = "退出群聊",
                        fontSize = 15.sp,
                        color = Color(0xFFFF3B30),
                        fontWeight = FontWeight.Medium
                    )
                }
            }

            Spacer(Modifier.height(32.dp))
        }
    }
}
