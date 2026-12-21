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
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Divider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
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
import java.net.URLEncoder
import com.phoneuse.mqq.data.Contact
import com.phoneuse.mqq.data.QQGroup
import com.phoneuse.mqq.data.SeedLoader
import com.phoneuse.mqq.data.WorldBus
import com.phoneuse.mqq.ui.theme.QQColors

@Composable
fun SearchResultsScreen(navController: NavController, query: String) {
    val context = LocalContext.current
    val worldVersion by WorldBus.version.collectAsState()
    val matchingContacts = remember(worldVersion, query) { SeedLoader.searchContacts(context, query) }
    val matchingGroups = remember(worldVersion, query) { SeedLoader.searchGroups(context, query) }
    val hasResults = matchingContacts.isNotEmpty() || matchingGroups.isNotEmpty()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(QQColors.Surface)
    ) {
        // Top bar: search field showing query + cancel
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp)
                .background(Color.White)
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(36.dp)
                    .background(QQColors.SearchBarBg, RoundedCornerShape(18.dp))
                    .padding(horizontal = 14.dp),
                contentAlignment = Alignment.CenterStart
            ) {
                Text(
                    query,
                    color = QQColors.TextPrimary,
                    fontSize = 14.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(Modifier.width(8.dp))
            TextButton(onClick = { navController.popBackStack() }) {
                Text("取消", color = QQColors.TextPrimary, fontSize = 15.sp)
            }
        }

        Divider(color = QQColors.Divider)

        if (!hasResults) {
            // No results
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    "未找到相关结果",
                    color = QQColors.TextSecondary,
                    fontSize = 15.sp
                )
            }
        } else {
            LazyColumn(modifier = Modifier.fillMaxSize()) {
                // "最常使用" section - matching contacts
                if (matchingContacts.isNotEmpty()) {
                    item {
                        ResultSectionHeader("最常使用")
                    }
                    items(matchingContacts) { contact ->
                        ContactResultItem(contact = contact, onClick = {
                            navController.navigate("friend_profile/${contact.id}")
                        })
                    }
                }

                // "群聊" section - matching groups
                if (matchingGroups.isNotEmpty()) {
                    item {
                        ResultSectionHeader("群聊")
                    }
                    items(matchingGroups) { group ->
                        GroupResultItem(group = group, query = query, onClick = {
                            navController.navigate("group_info/${group.id}")
                        })
                    }
                }

                // Bottom link for more results
                item {
                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color.White)
                            .clickable {
                                navController.navigate("search_results/${URLEncoder.encode(query, "UTF-8")}")
                            }
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Default.Search,
                            contentDescription = null,
                            tint = QQColors.Primary,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(Modifier.width(12.dp))
                        Text(
                            "搜索综合结果（人/群/频道等更多内容）",
                            color = QQColors.Primary,
                            fontSize = 14.sp
                        )
                    }
                    Divider(color = QQColors.Divider)
                }

                item { Spacer(Modifier.height(32.dp)) }
            }
        }
    }
}

@Composable
private fun ResultSectionHeader(title: String) {
    Column {
        Spacer(Modifier.height(8.dp))
        Text(
            title,
            color = QQColors.TextSecondary,
            fontSize = 13.sp,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
        )
    }
}

@Composable
private fun ContactResultItem(contact: Contact, onClick: () -> Unit) {
    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color.White)
                .clickable(onClick = onClick)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Avatar
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(QQColors.Primary.copy(alpha = 0.15f)),
                contentAlignment = Alignment.Center
            ) {
                Text(contact.avatarEmoji, fontSize = 20.sp)
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    contact.nickname,
                    color = QQColors.TextPrimary,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Medium
                )
            }
            Text(
                "联系人",
                color = QQColors.TextSecondary,
                fontSize = 13.sp
            )
        }
        Divider(
            color = QQColors.Divider,
            modifier = Modifier.padding(start = 68.dp)
        )
    }
}

@Composable
private fun GroupResultItem(group: QQGroup, query: String, onClick: () -> Unit) {
    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color.White)
                .clickable(onClick = onClick)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Avatar
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(QQColors.Primary.copy(alpha = 0.15f)),
                contentAlignment = Alignment.Center
            ) {
                Text(group.avatarEmoji, fontSize = 20.sp)
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        group.name,
                        color = QQColors.TextPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        "(${group.memberCount}人)",
                        color = QQColors.TextSecondary,
                        fontSize = 13.sp
                    )
                }
                Spacer(Modifier.height(2.dp))
                Text(
                    "包含: $query",
                    color = QQColors.TextSecondary,
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Divider(
            color = QQColors.Divider,
            modifier = Modifier.padding(start = 68.dp)
        )
    }
}
