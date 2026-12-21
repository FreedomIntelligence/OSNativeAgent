package com.phoneuse.mqq.ui.screens

import android.widget.Toast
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
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.Circle
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Divider
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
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
import com.phoneuse.mqq.data.QQDatabase
import com.phoneuse.mqq.data.SeedLoader
import com.phoneuse.mqq.ui.theme.QQColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CreateGroupScreen(navController: NavController) {
    val context = LocalContext.current
    val allContacts = remember { SeedLoader.getContacts(context) }
    val db = remember { QQDatabase(context) }

    var searchQuery by remember { mutableStateOf("") }
    var groupName by remember { mutableStateOf("") }
    val selectedIds = remember { mutableStateListOf<Int>() }

    val displayContacts = remember(searchQuery) {
        if (searchQuery.isBlank()) allContacts
        else {
            val q = searchQuery.lowercase()
            allContacts.filter {
                it.nickname.lowercase().contains(q) || it.qqNumber.contains(q)
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("发起群聊", fontSize = 18.sp, fontWeight = FontWeight.Bold) },
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "返回")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color.White,
                    titleContentColor = QQColors.TextPrimary
                )
            )
        },
        containerColor = QQColors.Surface
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            // Group name input
            OutlinedTextField(
                value = groupName,
                onValueChange = { groupName = it },
                placeholder = { Text("群聊名称（选填）", color = QQColors.TextSecondary) },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = QQColors.Primary,
                    unfocusedBorderColor = QQColors.Divider,
                    focusedContainerColor = Color.White,
                    unfocusedContainerColor = Color.White
                ),
                shape = RoundedCornerShape(8.dp)
            )

            // Search bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
                    .background(QQColors.SearchBarBg, RoundedCornerShape(20.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Default.Search, contentDescription = null, tint = QQColors.TextSecondary, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                androidx.compose.foundation.text.BasicTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                    decorationBox = { inner ->
                        if (searchQuery.isEmpty()) Text("搜索联系人", color = QQColors.TextSecondary, fontSize = 14.sp)
                        inner()
                    }
                )
            }

            // Selected count
            Text(
                text = "已选择 ${selectedIds.size} 人${if (selectedIds.size >= 2) "（至少选2人）" else ""}",
                fontSize = 13.sp,
                color = if (selectedIds.size >= 2) QQColors.Primary else QQColors.TextSecondary,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
            )

            Divider(color = QQColors.Divider)

            // Contact list with checkboxes
            LazyColumn(modifier = Modifier.weight(1f)) {
                items(displayContacts, key = { it.id }) { contact ->
                    val isSelected = contact.id in selectedIds
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color.White)
                            .clickable {
                                if (isSelected) selectedIds.remove(contact.id)
                                else selectedIds.add(contact.id)
                            }
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = if (isSelected) Icons.Filled.CheckCircle else Icons.Outlined.Circle,
                            contentDescription = null,
                            tint = if (isSelected) QQColors.Primary else QQColors.TextSecondary,
                            modifier = Modifier.size(24.dp)
                        )
                        Spacer(Modifier.width(12.dp))
                        Box(
                            modifier = Modifier
                                .size(40.dp)
                                .clip(CircleShape)
                                .background(QQColors.Surface),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(contact.avatarEmoji, fontSize = 20.sp)
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(contact.nickname, fontSize = 15.sp, color = QQColors.TextPrimary)
                            Text(contact.signature, fontSize = 12.sp, color = QQColors.TextSecondary, maxLines = 1)
                        }
                    }
                    Divider(color = QQColors.Divider, modifier = Modifier.padding(start = 88.dp))
                }
            }

            // Create button at bottom
            Button(
                onClick = {
                    if (selectedIds.size < 2) {
                        Toast.makeText(context, "至少选择2人", Toast.LENGTH_SHORT).show()
                        return@Button
                    }
                    val names = selectedIds.mapNotNull { id ->
                        allContacts.find { it.id == id }?.nickname
                    }
                    val finalName = if (groupName.isNotBlank()) groupName
                        else names.take(3).joinToString("、") + if (names.size > 3) "..." else ""
                    val memberIdsStr = selectedIds.joinToString(",")
                    val convId = db.createConversation(finalName, "group", "\uD83D\uDC65", memberIdsStr)
                    db.logEvent("create_group", "group", convId.toInt(), finalName)
                    Toast.makeText(context, "群聊「$finalName」创建成功", Toast.LENGTH_SHORT).show()
                    // Navigate to the new chat using negative convId to distinguish from seed conversations
                    navController.popBackStack()
                    navController.navigate("chat/${-convId.toInt()}")
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (selectedIds.size >= 2) QQColors.Primary else QQColors.Primary.copy(alpha = 0.4f)
                ),
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp)
                    .height(48.dp)
            ) {
                Text("创建群聊 (${selectedIds.size})", fontSize = 16.sp, color = Color.White, fontWeight = FontWeight.Bold)
            }
        }
    }
}
