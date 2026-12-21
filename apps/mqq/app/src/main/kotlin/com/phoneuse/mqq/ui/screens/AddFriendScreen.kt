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
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Divider
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import com.phoneuse.mqq.data.Contact
import com.phoneuse.mqq.data.SeedLoader
import com.phoneuse.mqq.ui.theme.QQColors

@Composable
fun AddFriendScreen(navController: NavController) {
    val context = LocalContext.current
    val allContacts = remember { SeedLoader.getContacts(context) }
    var searchQuery by remember { mutableStateOf("") }

    // Show contacts 26-30 as "people you may know" suggestions
    val suggestedContacts = remember {
        allContacts.filter { it.id in 26..30 }
    }

    val allGroups = remember { SeedLoader.getGroups(context) }

    // Filter by search if user typed something
    val displayContacts = remember(searchQuery) {
        if (searchQuery.isBlank()) {
            suggestedContacts
        } else {
            val q = searchQuery.lowercase()
            allContacts.filter {
                it.nickname.lowercase().contains(q) ||
                    it.qqNumber.contains(q) ||
                    it.location.lowercase().contains(q)
            }
        }
    }

    val displayGroups = remember(searchQuery) {
        if (searchQuery.isBlank()) emptyList()
        else {
            val q = searchQuery.lowercase()
            allGroups.filter { it.name.lowercase().contains(q) }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.White)
    ) {
        // Top bar: back + search field + cancel
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(QQColors.Primary)
                .padding(horizontal = 8.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "<",
                color = Color.White,
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .clickable { navController.popBackStack() }
                    .padding(horizontal = 8.dp)
            )

            TextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = {
                    Text(
                        "QQ号/QID/手机号/群",
                        color = Color.White.copy(alpha = 0.6f),
                        fontSize = 14.sp
                    )
                },
                singleLine = true,
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = QQColors.PrimaryDark,
                    unfocusedContainerColor = QQColors.PrimaryDark,
                    focusedTextColor = Color.White,
                    unfocusedTextColor = Color.White,
                    cursorColor = Color.White,
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent
                ),
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier
                    .weight(1f)
                    .height(44.dp)
            )

            Spacer(Modifier.width(8.dp))

            Text(
                text = "取消",
                color = Color.White,
                fontSize = 15.sp,
                modifier = Modifier
                    .clickable { navController.popBackStack() }
                    .padding(horizontal = 4.dp)
            )
        }

        // Section header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(QQColors.Surface)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "可能想认识的人",
                fontSize = 14.sp,
                color = QQColors.TextSecondary,
                fontWeight = FontWeight.Medium
            )
        }

        Divider(color = QQColors.Divider, thickness = 0.5.dp)

        // Results list
        LazyColumn(modifier = Modifier.fillMaxSize()) {
            // Group results
            if (displayGroups.isNotEmpty()) {
                item {
                    Text(
                        "群聊",
                        fontSize = 13.sp,
                        color = QQColors.TextSecondary,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(QQColors.Surface)
                            .padding(horizontal = 16.dp, vertical = 8.dp)
                    )
                }
                items(displayGroups) { group ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color.White)
                            .clickable { navController.navigate("group_info/${group.id}") }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .background(QQColors.Surface),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(group.avatarEmoji, fontSize = 24.sp)
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(group.name, fontSize = 16.sp, color = QQColors.TextPrimary, fontWeight = FontWeight.Medium)
                            Text("${group.memberCount}人", fontSize = 13.sp, color = QQColors.TextSecondary)
                        }
                    }
                    Divider(color = QQColors.Divider, thickness = 0.5.dp, modifier = Modifier.padding(start = 72.dp))
                }
            }

            // Contact results header
            if (searchQuery.isNotBlank() && displayContacts.isNotEmpty()) {
                item {
                    Text(
                        "联系人",
                        fontSize = 13.sp,
                        color = QQColors.TextSecondary,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(QQColors.Surface)
                            .padding(horizontal = 16.dp, vertical = 8.dp)
                    )
                }
            }

            items(displayContacts) { contact ->
                SuggestedContactItem(
                    contact = contact,
                    onAddClick = {
                        navController.navigate("send_friend_request/${contact.id}")
                    }
                )
                Divider(
                    color = QQColors.Divider,
                    thickness = 0.5.dp,
                    modifier = Modifier.padding(start = 72.dp)
                )
            }

            if (displayContacts.isEmpty() && displayGroups.isEmpty()) {
                item {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(32.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "没有找到匹配的联系人或群",
                            color = QQColors.TextSecondary,
                            fontSize = 14.sp
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SuggestedContactItem(
    contact: Contact,
    onAddClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color.White)
            .clickable { onAddClick() }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Avatar emoji
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(CircleShape)
                .background(QQColors.Surface),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = contact.avatarEmoji,
                fontSize = 24.sp
            )
        }

        Spacer(Modifier.width(12.dp))

        // Info column
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = contact.nickname,
                fontSize = 16.sp,
                color = QQColors.TextPrimary,
                fontWeight = FontWeight.Medium
            )
            Spacer(Modifier.height(3.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                // Gender icon
                val genderIcon = if (contact.gender == "男") "♂" else "♀"
                val genderColor = if (contact.gender == "男") Color(0xFF4A90D9) else Color(0xFFE86CA4)
                Text(
                    text = genderIcon,
                    fontSize = 12.sp,
                    color = genderColor
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    text = "${contact.age}岁",
                    fontSize = 12.sp,
                    color = QQColors.TextSecondary
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = contact.constellation,
                    fontSize = 12.sp,
                    color = QQColors.TextSecondary
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = contact.location,
                    fontSize = 12.sp,
                    color = QQColors.TextSecondary
                )
            }
            // Common friends hint
            val commonCount = (1..5).random()
            Text(
                text = "${commonCount}位共同好友",
                fontSize = 12.sp,
                color = QQColors.TextSecondary
            )
        }

        // Add button
        Button(
            onClick = { onAddClick() },
            colors = ButtonDefaults.buttonColors(
                containerColor = QQColors.Primary
            ),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.height(32.dp)
        ) {
            Text(
                text = "添加",
                fontSize = 13.sp,
                color = Color.White
            )
        }
    }
}
