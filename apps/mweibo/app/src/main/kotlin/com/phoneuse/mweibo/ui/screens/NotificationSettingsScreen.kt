package com.phoneuse.mweibo.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import android.widget.Toast
import com.phoneuse.mweibo.data.WeiboDatabase
import com.phoneuse.mweibo.ui.theme.WeiboColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NotificationSettingsScreen(navController: NavController) {
    val context = LocalContext.current
    val db = remember { WeiboDatabase(context) }
    val preferences = remember { com.phoneuse.mweibo.data.NotificationPreferences(context) }
    var likesEnabled by remember { mutableStateOf(preferences.enabled("likes")) }
    var commentsEnabled by remember { mutableStateOf(preferences.enabled("comments")) }
    var followsEnabled by remember { mutableStateOf(preferences.enabled("follows")) }
    var authorsEnabled by remember { mutableStateOf(preferences.enabled("author_posts")) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("通知设置") },
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "返回")
                    }
                }
            )
        }
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            NotificationToggle("已关注作者的新微博提醒", authorsEnabled) {
                authorsEnabled = it
                preferences.set("author_posts", it)
            }
            Text("互动通知", fontSize = 13.sp, color = androidx.compose.ui.graphics.Color.Gray,
                modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp))

            NotificationToggle("接收点赞通知", likesEnabled) {
                likesEnabled = it
                preferences.set("likes", it)
                db.logEvent("change_setting", "notification", null,
                    "点赞通知:${if (it) "true" else "false"}")
            }
            NotificationToggle("接收评论通知", commentsEnabled) {
                commentsEnabled = it
                preferences.set("comments", it)
                db.logEvent("change_setting", "notification", null,
                    "评论通知:${if (it) "true" else "false"}")
            }
            NotificationToggle("接收新粉丝通知", followsEnabled) {
                followsEnabled = it
                preferences.set("follows", it)
                db.logEvent("change_setting", "notification", null,
                    "粉丝通知:${if (it) "true" else "false"}")
            }

            Divider(color = WeiboColors.Divider, thickness = 8.dp)
            Text("系统通知", fontSize = 13.sp, color = androidx.compose.ui.graphics.Color.Gray,
                modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp))
            var sysEnabled by remember { mutableStateOf(preferences.enabled("system")) }
            var actEnabled by remember { mutableStateOf(preferences.enabled("activity")) }
            NotificationToggle("接收系统消息", sysEnabled) {
                sysEnabled = it
                preferences.set("system", it)
                db.logEvent("change_setting", "notification", null, "系统消息:${if (it) "true" else "false"}")
            }
            NotificationToggle("接收活动通知", actEnabled) {
                actEnabled = it
                preferences.set("activity", it)
                db.logEvent("change_setting", "notification", null, "活动通知:${if (it) "true" else "false"}")
            }
        }
    }
}

@Composable
fun NotificationToggle(title: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title, fontSize = 16.sp, modifier = Modifier.weight(1f))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(checkedTrackColor = WeiboColors.Primary)
        )
    }
    Divider(color = WeiboColors.Divider)
}
