package com.phoneuse.mqq.ui.screens

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Divider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import com.phoneuse.mqq.data.QQDatabase
import com.phoneuse.mqq.ui.theme.QQColors

@Composable
fun PublishPostScreen(navController: NavController) {
    val context = LocalContext.current
    val db = remember { QQDatabase(context) }

    var content by rememberSaveable { mutableStateOf("") }
    var selectedTopic by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedLocation by rememberSaveable { mutableStateOf<String?>(null) }
    var showDiscard by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf("") }
    val scrollState = rememberScrollState()

    val locationOptions = listOf("深圳市", "北京市", "上海市", "广州市", "杭州市", "成都市")
    fun closeEditor() {
        if (content.isNotBlank() || selectedTopic != null || selectedLocation != null) showDiscard = true
        else navController.popBackStack()
    }
    BackHandler { closeEditor() }
    if (showDiscard) {
        AlertDialog(
            onDismissRequest = { showDiscard = false },
            title = { Text("放弃编辑？") },
            text = { Text("尚未发布的内容将被丢弃。") },
            confirmButton = { TextButton(onClick = { showDiscard = false; navController.popBackStack() }) { Text("放弃") } },
            dismissButton = { TextButton(onClick = { showDiscard = false }) { Text("继续编辑") } },
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.White)
    ) {
        // Top bar: X button + "发布" button
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = { closeEditor() }) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "关闭",
                    tint = QQColors.TextPrimary
                )
            }

            Spacer(Modifier.weight(1f))

            Button(
                onClick = {
                    if (content.isNotBlank()) {
                        try {
                            db.addPost(content = content, topic = selectedTopic, location = selectedLocation)
                            Toast.makeText(context, "发布成功", Toast.LENGTH_SHORT).show()
                            navController.popBackStack()
                        } catch (failure: Exception) {
                            android.util.Log.w("QQ", "Post publish failed", failure)
                            errorMessage = "发布失败，内容已保留，请重试。"
                        }
                    } else {
                        Toast.makeText(context, "请输入内容", Toast.LENGTH_SHORT).show()
                    }
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (content.isNotBlank()) QQColors.Primary else QQColors.Primary.copy(alpha = 0.4f)
                ),
                shape = RoundedCornerShape(18.dp),
                enabled = content.isNotBlank()
            ) {
                Text(
                    text = "发布",
                    fontSize = 14.sp,
                    color = Color.White,
                    fontWeight = FontWeight.Bold
                )
            }
        }

        Divider(color = QQColors.Divider, thickness = 0.5.dp)

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(scrollState)
                .padding(16.dp)
        ) {
            // Content text area
            OutlinedTextField(
                value = content,
                onValueChange = { content = it.take(500); errorMessage = "" },
                placeholder = {
                    Text(
                        "分享新鲜事...",
                        color = QQColors.TextSecondary,
                        fontSize = 16.sp
                    )
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(200.dp),
                maxLines = 10,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = Color.Transparent,
                    unfocusedBorderColor = Color.Transparent,
                    focusedContainerColor = Color.Transparent,
                    unfocusedContainerColor = Color.Transparent,
                    focusedTextColor = QQColors.TextPrimary,
                    unfocusedTextColor = QQColors.TextPrimary,
                    cursorColor = QQColors.Primary
                )
            )

            // Character count
            Text(
                text = "${content.length}/500",
                fontSize = 12.sp,
                color = QQColors.TextSecondary,
                modifier = Modifier.align(Alignment.End)
            )
            if (errorMessage.isNotEmpty()) {
                Text(errorMessage, color = Color(0xFFB3261E), fontSize = 13.sp)
            }

            Spacer(Modifier.height(16.dp))
            Divider(color = QQColors.Divider, thickness = 0.5.dp)
            Spacer(Modifier.height(12.dp))

            // Add topic option
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        if (selectedTopic == null) {
                            selectedTopic = "生活日常"
                            Toast.makeText(context, "已添加话题: #生活日常", Toast.LENGTH_SHORT).show()
                        } else {
                            // Cycle through topics
                            val topicList = listOf("生活日常", "工作分享", "美食推荐", "旅行日记", "心情随笔")
                            val currentIdx = topicList.indexOf(selectedTopic)
                            val nextIdx = (currentIdx + 1) % topicList.size
                            selectedTopic = topicList[nextIdx]
                            Toast.makeText(context, "已切换话题: #${topicList[nextIdx]}", Toast.LENGTH_SHORT).show()
                        }
                    }
                    .padding(vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(text = "#", fontSize = 18.sp, color = QQColors.Primary, fontWeight = FontWeight.Bold)
                Spacer(Modifier.width(8.dp))
                Text(
                    text = if (selectedTopic != null) "话题: #${selectedTopic}" else "添加话题",
                    fontSize = 15.sp,
                    color = if (selectedTopic != null) QQColors.Primary else QQColors.TextPrimary
                )
                Spacer(Modifier.weight(1f))
                Text(
                    text = if (selectedTopic != null) "修改 >" else ">",
                    fontSize = 13.sp,
                    color = QQColors.TextSecondary
                )
            }

            Divider(color = QQColors.Divider, thickness = 0.5.dp)

            // Add location option
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        if (selectedLocation == null) {
                            selectedLocation = locationOptions[0]
                            Toast.makeText(context, "已添加地点: ${locationOptions[0]}", Toast.LENGTH_SHORT).show()
                        } else {
                            val currentIdx = locationOptions.indexOf(selectedLocation)
                            val nextIdx = (currentIdx + 1) % locationOptions.size
                            selectedLocation = locationOptions[nextIdx]
                            Toast.makeText(context, "已切换地点: ${locationOptions[nextIdx]}", Toast.LENGTH_SHORT).show()
                        }
                    }
                    .padding(vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(text = "\uD83D\uDCCD", fontSize = 16.sp)
                Spacer(Modifier.width(8.dp))
                Text(
                    text = if (selectedLocation != null) "地点: ${selectedLocation}" else "添加地点",
                    fontSize = 15.sp,
                    color = if (selectedLocation != null) QQColors.Primary else QQColors.TextPrimary
                )
                Spacer(Modifier.weight(1f))
                Text(
                    text = if (selectedLocation != null) "修改 >" else ">",
                    fontSize = 13.sp,
                    color = QQColors.TextSecondary
                )
            }

            Divider(color = QQColors.Divider, thickness = 0.5.dp)
            Spacer(Modifier.height(16.dp))

            // The current local feed has one audience; do not offer an
            // unimplemented privacy choice that would misrepresent delivery.
            Text(
                text = "发布范围",
                fontSize = 14.sp,
                color = QQColors.TextSecondary,
                fontWeight = FontWeight.Medium
            )
            Spacer(Modifier.height(10.dp))

            Text("公开动态。当前不提供好友可见或仅自己可见的发布方式。",
                fontSize = 13.sp, color = QQColors.TextSecondary)
        }
    }
}
