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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Divider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import com.phoneuse.mqq.data.QQDatabase
import com.phoneuse.mqq.data.SeedLoader
import com.phoneuse.mqq.ui.theme.QQColors

@Composable
fun SendFriendRequestScreen(navController: NavController, contactId: Int) {
    val context = LocalContext.current
    val contact = remember { SeedLoader.getContact(context, contactId) }
    val currentUser = remember { SeedLoader.getCurrentUser(context) }
    val db = remember { QQDatabase(context) }

    var verificationMessage by remember { mutableStateOf("我是${currentUser.nickname}") }
    var remarkName by remember { mutableStateOf("") }
    var hideMyPosts by remember { mutableStateOf(false) }
    val scrollState = rememberScrollState()

    if (contact == null) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            Text("联系人不存在", color = QQColors.TextSecondary, fontSize = 16.sp)
        }
        return
    }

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
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "取消",
                fontSize = 15.sp,
                color = QQColors.TextPrimary,
                modifier = Modifier.clickable { navController.popBackStack() }
            )
            Spacer(Modifier.weight(1f))
            Text(
                text = "添加好友",
                fontSize = 17.sp,
                color = QQColors.TextPrimary,
                fontWeight = FontWeight.Bold
            )
            Spacer(Modifier.weight(1f))
            // Invisible spacer to balance layout
            Text(
                text = "取消",
                fontSize = 15.sp,
                color = Color.Transparent
            )
        }

        Divider(color = QQColors.Divider, thickness = 0.5.dp)

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(scrollState)
        ) {
            Spacer(Modifier.height(16.dp))

            // Contact info card
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color.White)
                    .padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(
                    modifier = Modifier
                        .size(64.dp)
                        .clip(CircleShape)
                        .background(QQColors.Surface),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = contact.avatarEmoji,
                        fontSize = 32.sp
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    text = contact.nickname,
                    fontSize = 18.sp,
                    color = QQColors.TextPrimary,
                    fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "QQ号: ${contact.qqNumber}",
                    fontSize = 13.sp,
                    color = QQColors.TextSecondary
                )
            }

            Spacer(Modifier.height(12.dp))

            // Verification message section
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color.White)
                    .padding(16.dp)
            ) {
                Text(
                    text = "填写验证信息",
                    fontSize = 14.sp,
                    color = QQColors.TextSecondary,
                    fontWeight = FontWeight.Medium
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = verificationMessage,
                    onValueChange = { verificationMessage = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = false,
                    maxLines = 3,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = QQColors.Primary,
                        unfocusedBorderColor = QQColors.Divider,
                        focusedContainerColor = Color.White,
                        unfocusedContainerColor = Color.White
                    )
                )
            }

            Spacer(Modifier.height(12.dp))

            // Remark name section
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color.White)
                    .padding(16.dp)
            ) {
                Text(
                    text = "设置对方备注",
                    fontSize = 14.sp,
                    color = QQColors.TextSecondary,
                    fontWeight = FontWeight.Medium
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = remarkName,
                    onValueChange = { remarkName = it },
                    placeholder = {
                        Text(
                            "输入备注",
                            color = QQColors.TextSecondary,
                            fontSize = 15.sp
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = QQColors.Primary,
                        unfocusedBorderColor = QQColors.Divider,
                        focusedContainerColor = Color.White,
                        unfocusedContainerColor = Color.White
                    )
                )
            }

            Spacer(Modifier.height(12.dp))

            // Group setting
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color.White)
                    .clickable {
                        Toast.makeText(context, "分组设置", Toast.LENGTH_SHORT).show()
                    }
                    .padding(horizontal = 16.dp, vertical = 16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "分组设置",
                    fontSize = 15.sp,
                    color = QQColors.TextPrimary
                )
                Spacer(Modifier.weight(1f))
                Text(
                    text = "未知分组",
                    fontSize = 14.sp,
                    color = QQColors.TextSecondary
                )
                Spacer(Modifier.width(4.dp))
                Icon(
                    imageVector = Icons.Default.KeyboardArrowRight,
                    contentDescription = null,
                    tint = QQColors.TextSecondary,
                    modifier = Modifier.size(20.dp)
                )
            }

            Divider(color = QQColors.Divider, thickness = 0.5.dp, modifier = Modifier.padding(start = 16.dp))

            // Privacy setting
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color.White)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "权限设置",
                        fontSize = 15.sp,
                        color = QQColors.TextPrimary
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = "不让他看我的动态",
                        fontSize = 13.sp,
                        color = QQColors.TextSecondary
                    )
                }
                Switch(
                    checked = hideMyPosts,
                    onCheckedChange = { hideMyPosts = it },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color.White,
                        checkedTrackColor = QQColors.Primary,
                        uncheckedThumbColor = Color.White,
                        uncheckedTrackColor = QQColors.Divider
                    )
                )
            }

            Spacer(Modifier.height(32.dp))

            // Send button
            Button(
                onClick = {
                    db.addFriendRequest(
                        targetId = contact.id,
                        targetName = contact.nickname,
                        message = verificationMessage
                    )
                    db.logEvent(
                        eventType = "send_friend_request",
                        targetType = "contact",
                        targetId = contact.id,
                        payload = verificationMessage
                    )
                    Toast.makeText(context, "已发送请求", Toast.LENGTH_SHORT).show()
                    navController.popBackStack()
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = QQColors.Primary
                ),
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp)
                    .height(48.dp)
            ) {
                Text(
                    text = "发送",
                    fontSize = 17.sp,
                    color = Color.White,
                    fontWeight = FontWeight.Bold
                )
            }

            Spacer(Modifier.height(24.dp))
        }
    }
}
