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
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Group
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Divider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import com.phoneuse.mqq.data.Contact
import com.phoneuse.mqq.data.FriendGroup
import com.phoneuse.mqq.data.QQDatabase
import com.phoneuse.mqq.data.SeedLoader
import com.phoneuse.mqq.ui.theme.QQColors
import kotlinx.coroutines.launch

@Composable
fun ContactsScreen(navController: NavController) {
    val context = LocalContext.current
    val contacts = remember { SeedLoader.getContacts(context) }
    val friendGroups = remember { SeedLoader.getFriendGroups(context) }
    val groups = remember { SeedLoader.getGroups(context) }
    val currentUser = remember { SeedLoader.getCurrentUser(context) }
    val db = remember { QQDatabase(context) }

    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    var selectedTabIndex by remember { mutableStateOf(0) }
    val tabs = listOf("\u5206\u7ec4", "\u597d\u53cb", "\u7fa4\u804a", "\u9891\u9053", "\u673a\u5668\u4eba", "\u8bbe\u5907")

    // Suggested contacts (first 2 contacts not in "special care" group)
    val suggestedContacts = remember {
        contacts.filter { it.groupName != "\u7279\u522b\u5173\u5fc3" }.take(2)
    }

    Box(modifier = Modifier.fillMaxSize()) {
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
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.3f))
                        .clickable { navController.navigate("my_profile") },
                    contentAlignment = Alignment.Center
                ) {
                    Text(text = currentUser.avatarEmoji, fontSize = 20.sp)
                }

                Spacer(modifier = Modifier.width(8.dp))

                Text(
                    text = "\u8054\u7cfb\u4eba",
                    color = Color.White,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f)
                )

                IconButton(onClick = { navController.navigate("add_friend") }) {
                    Icon(
                        imageVector = Icons.Default.PersonAdd,
                        contentDescription = "\u6dfb\u52a0\u597d\u53cb",
                        tint = Color.White,
                        modifier = Modifier.size(24.dp)
                    )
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
                    Text(text = "\u641c\u7d22", color = QQColors.TextSecondary, fontSize = 14.sp)
                }
            }

            // "Suggested contacts" section
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFFF8F9FB))
                    .padding(horizontal = 16.dp, vertical = 10.dp)
            ) {
                Text(
                    text = "\u53ef\u80fd\u60f3\u8ba4\u8bc6\u7684\u4eba",
                    color = QQColors.TextSecondary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium
                )
                Spacer(modifier = Modifier.height(8.dp))
                suggestedContacts.forEach { contact ->
                    SuggestedContactItem(
                        contact = contact,
                        onAdd = {
                            db.addFriendRequest(contact.id, contact.nickname, null)
                            scope.launch {
                                snackbarHostState.showSnackbar("\u5df2\u53d1\u9001\u597d\u53cb\u8bf7\u6c42\u7ed9${contact.nickname}")
                            }
                        }
                    )
                }
            }

            // Quick entries
            Divider(color = QQColors.Divider, thickness = 0.5.dp)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { navController.navigate("new_friends") }
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(Color(0xFFFF9800)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Default.PersonAdd, contentDescription = null, tint = Color.White, modifier = Modifier.size(22.dp))
                }
                Spacer(modifier = Modifier.width(12.dp))
                Text(text = "\u65b0\u670b\u53cb", fontSize = 16.sp, color = QQColors.TextPrimary, modifier = Modifier.weight(1f))
                Icon(Icons.Default.ChevronRight, contentDescription = null, tint = QQColors.TextSecondary)
            }

            Divider(color = QQColors.Divider, thickness = 0.5.dp, modifier = Modifier.padding(start = 68.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        scope.launch { snackbarHostState.showSnackbar("\u7fa4\u901a\u77e5\u529f\u80fd\u5f00\u53d1\u4e2d") }
                    }
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(Color(0xFF2196F3)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Default.Notifications, contentDescription = null, tint = Color.White, modifier = Modifier.size(22.dp))
                }
                Spacer(modifier = Modifier.width(12.dp))
                Text(text = "\u7fa4\u901a\u77e5", fontSize = 16.sp, color = QQColors.TextPrimary, modifier = Modifier.weight(1f))
                Icon(Icons.Default.ChevronRight, contentDescription = null, tint = QQColors.TextSecondary)
            }

            Divider(color = QQColors.Divider, thickness = 0.5.dp)

            // Tab row
            ScrollableTabRow(
                selectedTabIndex = selectedTabIndex,
                containerColor = Color.White,
                contentColor = QQColors.Primary,
                edgePadding = 0.dp,
                divider = { Divider(color = QQColors.Divider, thickness = 0.5.dp) }
            ) {
                tabs.forEachIndexed { index, title ->
                    Tab(
                        selected = selectedTabIndex == index,
                        onClick = { selectedTabIndex = index },
                        text = {
                            Text(
                                text = title,
                                fontSize = 14.sp,
                                fontWeight = if (selectedTabIndex == index) FontWeight.Bold else FontWeight.Normal,
                                color = if (selectedTabIndex == index) QQColors.Primary else QQColors.TextSecondary
                            )
                        }
                    )
                }
            }

            // Tab content
            when (selectedTabIndex) {
                0 -> FriendGroupsTab(navController, friendGroups, contacts)
                1 -> AllFriendsTab(navController, contacts)
                2 -> GroupChatsTab(navController, groups)
                3 -> ChannelsTabInContacts(navController)
                4 -> RobotsTab()
                5 -> DevicesTab()
            }
        }

        // Snackbar host
        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier.align(Alignment.BottomCenter)
        )
    }
}

@Composable
private fun SuggestedContactItem(contact: Contact, onAdd: () -> Unit) {
    val avatarBgColors = listOf(
        Color(0xFF4FC3F7), Color(0xFF81C784), Color(0xFFFFB74D),
        Color(0xFFE57373), Color(0xFF9575CD), Color(0xFF4DD0E1)
    )
    val avatarBg = avatarBgColors[contact.id % avatarBgColors.size]

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(44.dp)
                .clip(CircleShape)
                .background(avatarBg),
            contentAlignment = Alignment.Center
        ) {
            Text(text = contact.avatarEmoji, fontSize = 22.sp)
        }
        Spacer(modifier = Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = contact.nickname,
                fontSize = 15.sp,
                color = QQColors.TextPrimary,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = "${contact.age}\u5c81 \u00b7 ${contact.constellation}",
                fontSize = 12.sp,
                color = QQColors.TextSecondary
            )
        }
        Button(
            onClick = onAdd,
            colors = ButtonDefaults.buttonColors(
                containerColor = QQColors.Primary,
                contentColor = Color.White
            ),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.height(32.dp)
        ) {
            Text(text = "\u6dfb\u52a0", fontSize = 12.sp)
        }
    }
}

@Composable
private fun FriendGroupsTab(
    navController: NavController,
    friendGroups: List<FriendGroup>,
    allContacts: List<Contact>
) {
    val expandedGroups = remember { mutableStateOf(setOf<Int>()) }

    LazyColumn(modifier = Modifier.fillMaxSize()) {
        friendGroups.forEach { group ->
            val isExpanded = group.id in expandedGroups.value
            val groupContacts = group.contactIds.mapNotNull { id -> allContacts.find { it.id == id } }
            val onlineCount = groupContacts.count { it.onlineStatus == "\u5728\u7ebf" }

            item(key = "group_header_${group.id}") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            expandedGroups.value = if (isExpanded) {
                                expandedGroups.value - group.id
                            } else {
                                expandedGroups.value + group.id
                            }
                        }
                        .background(Color(0xFFF8F9FB))
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = if (isExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        contentDescription = null,
                        tint = QQColors.TextSecondary,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = group.name,
                        fontSize = 14.sp,
                        color = QQColors.TextPrimary,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = "$onlineCount/${groupContacts.size}",
                        fontSize = 12.sp,
                        color = QQColors.TextSecondary
                    )
                }
                Divider(color = QQColors.Divider, thickness = 0.5.dp)
            }

            if (isExpanded) {
                items(groupContacts, key = { "contact_${group.id}_${it.id}" }) { contact ->
                    ContactRow(contact = contact, onClick = {
                        navController.navigate("friend_profile/${contact.id}")
                    })
                }
            }
        }
    }
}

@Composable
private fun AllFriendsTab(navController: NavController, contacts: List<Contact>) {
    LazyColumn(modifier = Modifier.fillMaxSize()) {
        items(contacts, key = { "all_${it.id}" }) { contact ->
            ContactRow(contact = contact, onClick = {
                navController.navigate("friend_profile/${contact.id}")
            })
        }
    }
}

@Composable
private fun GroupChatsTab(navController: NavController, groups: List<com.phoneuse.mqq.data.QQGroup>) {
    LazyColumn(modifier = Modifier.fillMaxSize()) {
        items(groups, key = { "grp_${it.id}" }) { group ->
            val avatarBgColors = listOf(
                Color(0xFF4FC3F7), Color(0xFF81C784), Color(0xFFFFB74D),
                Color(0xFFE57373), Color(0xFF9575CD), Color(0xFF4DD0E1)
            )
            val avatarBg = avatarBgColors[group.id % avatarBgColors.size]

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { navController.navigate("group_info/${group.id}") }
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(avatarBg),
                    contentAlignment = Alignment.Center
                ) {
                    Text(text = group.avatarEmoji, fontSize = 22.sp)
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = group.name,
                        fontSize = 15.sp,
                        color = QQColors.TextPrimary,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "${group.memberCount}\u4eba",
                        fontSize = 12.sp,
                        color = QQColors.TextSecondary
                    )
                }
                Icon(Icons.Default.ChevronRight, contentDescription = null, tint = QQColors.TextSecondary)
            }
            Divider(color = QQColors.Divider, thickness = 0.5.dp, modifier = Modifier.padding(start = 72.dp))
        }
    }
}

@Composable
private fun ChannelsTabInContacts(navController: NavController) {
    val context = LocalContext.current
    val channels = remember { SeedLoader.getChannels(context) }

    LazyColumn(modifier = Modifier.fillMaxSize()) {
        items(channels, key = { "ch_${it.id}" }) { channel ->
            val avatarBgColors = listOf(
                Color(0xFF4FC3F7), Color(0xFF81C784), Color(0xFFFFB74D),
                Color(0xFFE57373), Color(0xFF9575CD), Color(0xFF4DD0E1)
            )
            val avatarBg = avatarBgColors[channel.id % avatarBgColors.size]

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { navController.navigate("tab_channels") {
                        popUpTo("tab_messages") { inclusive = false }
                        launchSingleTop = true
                    } }
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(avatarBg),
                    contentAlignment = Alignment.Center
                ) {
                    Text(text = channel.avatarEmoji, fontSize = 22.sp)
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = channel.name,
                        fontSize = 15.sp,
                        color = QQColors.TextPrimary,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        text = channel.description,
                        fontSize = 12.sp,
                        color = QQColors.TextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Divider(color = QQColors.Divider, thickness = 0.5.dp, modifier = Modifier.padding(start = 72.dp))
        }
    }
}

@Composable
private fun RobotsTab() {
    Box(
        modifier = Modifier.fillMaxSize().padding(32.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(text = "\ud83e\udd16", fontSize = 48.sp)
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = "\u6682\u65e0\u673a\u5668\u4eba",
                fontSize = 14.sp,
                color = QQColors.TextSecondary
            )
        }
    }
}

@Composable
private fun DevicesTab() {
    Box(
        modifier = Modifier.fillMaxSize().padding(32.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(text = "\ud83d\udcf1", fontSize = 48.sp)
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = "\u6682\u65e0\u5176\u4ed6\u8bbe\u5907\u5728\u7ebf",
                fontSize = 14.sp,
                color = QQColors.TextSecondary
            )
        }
    }
}

@Composable
private fun ContactRow(contact: Contact, onClick: () -> Unit) {
    val avatarBgColors = listOf(
        Color(0xFF4FC3F7), Color(0xFF81C784), Color(0xFFFFB74D),
        Color(0xFFE57373), Color(0xFF9575CD), Color(0xFF4DD0E1),
        Color(0xFFF06292), Color(0xFFAED581)
    )
    val avatarBg = avatarBgColors[contact.id % avatarBgColors.size]
    val isOnline = contact.onlineStatus == "\u5728\u7ebf"

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(contentAlignment = Alignment.BottomEnd) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(avatarBg),
                contentAlignment = Alignment.Center
            ) {
                Text(text = contact.avatarEmoji, fontSize = 22.sp)
            }
            if (isOnline) {
                Box(
                    modifier = Modifier
                        .size(12.dp)
                        .clip(CircleShape)
                        .background(Color.White)
                        .padding(1.dp)
                        .clip(CircleShape)
                        .background(QQColors.OnlineGreen)
                )
            }
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = contact.nickname,
                fontSize = 15.sp,
                color = QQColors.TextPrimary,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (contact.signature.isNotEmpty()) {
                Text(
                    text = contact.signature,
                    fontSize = 12.sp,
                    color = QQColors.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
    Divider(color = QQColors.Divider, thickness = 0.5.dp, modifier = Modifier.padding(start = 72.dp))
}
