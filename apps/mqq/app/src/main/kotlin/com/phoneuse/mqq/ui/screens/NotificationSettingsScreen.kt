package com.phoneuse.mqq.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material3.Divider
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import com.phoneuse.mqq.data.QQDatabase
import com.phoneuse.mqq.data.NotificationPreferences
import com.phoneuse.mqq.ui.theme.QQColors
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NotificationSettingsScreen(navController: NavController) {
    val context = LocalContext.current
    val db = remember { QQDatabase(context) }
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    val preferences = remember { NotificationPreferences(context) }
    val systemNotification = remember { mutableStateOf(preferences.enabled) }
    val messagePreview = remember { mutableStateOf(preferences.preview) }
    val voiceVideoReminder = remember { mutableStateOf(false) }
    val inAppBanner = remember { mutableStateOf(false) }
    val doNotDisturb = remember { mutableStateOf(preferences.doNotDisturb) }
    val birthdayReminder = remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = "消息通知",
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Medium
                    )
                },
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(
                            imageVector = Icons.Default.ArrowBack,
                            contentDescription = "返回"
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color.White,
                    titleContentColor = QQColors.TextPrimary
                )
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        containerColor = QQColors.Surface
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
        ) {
            // Section: 未打开QQ时
            NotificationSectionHeader("系统消息通知")

            NotificationToggleItem(
                label = "系统消息通知",
                checked = systemNotification.value,
                onCheckedChange = { checked ->
                    preferences.enabled = checked
                    systemNotification.value = checked
                    val status = if (checked) "on" else "off"
                    db.logEvent("toggle_notification", payload = "系统消息通知=$status")
                }
            )
            NotificationItemDivider()

            NotificationToggleItem(
                label = "通知显示消息预览",
                checked = messagePreview.value,
                onCheckedChange = { checked ->
                    preferences.preview = checked
                    messagePreview.value = checked
                    val status = if (checked) "on" else "off"
                    db.logEvent("toggle_notification", payload = "通知显示消息预览=$status")
                }
            )
            NotificationItemDivider()

            NotificationToggleItem(
                label = "语音和视频通话提醒",
                description = "当前版本不支持语音或视频来电", enabled = false,
                checked = voiceVideoReminder.value,
                onCheckedChange = { checked ->
                    voiceVideoReminder.value = checked
                    val status = if (checked) "on" else "off"
                    db.logEvent("toggle_notification", payload = "语音和视频通话提醒=$status")
                }
            )

            // Section: 打开QQ时
            NotificationSectionHeader("打开QQ时")

            NotificationToggleItem(
                label = "QQ内消息横幅",
                description = "当前版本使用系统通知，没有独立的应用内横幅", enabled = false,
                checked = inAppBanner.value,
                onCheckedChange = { checked ->
                    inAppBanner.value = checked
                    val status = if (checked) "on" else "off"
                    db.logEvent("toggle_notification", payload = "QQ内消息横幅=$status")
                }
            )

            // Section: 提醒方式
            NotificationSectionHeader("提醒方式")

            NotificationNavItem(
                label = "声音",
                onClick = {
                    scope.launch {
                        context.startActivity(if (android.os.Build.VERSION.SDK_INT >= 26)
                            android.content.Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName)
                        else android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:${context.packageName}")))
                    }
                }
            )
            NotificationItemDivider()

            NotificationNavItem(
                label = "振动",
                onClick = {
                    scope.launch {
                        context.startActivity(if (android.os.Build.VERSION.SDK_INT >= 26)
                            android.content.Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName)
                        else android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:${context.packageName}")))
                    }
                }
            )
            NotificationItemDivider()

            NotificationToggleItem(
                label = "勿扰模式",
                description = "打开后暂停所有消息推送，聊天消息仍会保存",
                checked = doNotDisturb.value,
                onCheckedChange = { checked ->
                    preferences.doNotDisturb = checked
                    doNotDisturb.value = checked
                    val status = if (checked) "on" else "off"
                    db.logEvent("toggle_notification", payload = "勿扰模式=$status")
                }
            )

            // Section: 通知内容
            NotificationSectionHeader("通知内容")

            NotificationToggleItem(
                label = "QQ提醒好友生日",
                description = "当前版本没有生日提醒服务", enabled = false,
                checked = birthdayReminder.value,
                onCheckedChange = { checked ->
                    birthdayReminder.value = checked
                    val status = if (checked) "on" else "off"
                    db.logEvent("toggle_notification", payload = "QQ提醒好友生日=$status")
                }
            )
            NotificationItemDivider()

            NotificationNavItem(
                label = "群消息通知管理",
                onClick = {
                    scope.launch {
                        navController.navigate("tab_contacts")
                    }
                }
            )
            NotificationItemDivider()

            NotificationNavItem(
                label = "临时会话",
                onClick = {
                    scope.launch {
                        snackbarHostState.showSnackbar("当前版本仅支持联系人和群会话")
                    }
                }
            )

            Spacer(Modifier.height(32.dp))
        }
    }
}

@Composable
private fun NotificationSectionHeader(title: String) {
    Text(
        text = title,
        fontSize = 13.sp,
        color = QQColors.TextSecondary,
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 20.dp, top = 20.dp, bottom = 8.dp, end = 20.dp)
    )
}

@Composable
private fun NotificationToggleItem(
    label: String,
    description: String? = null,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled) { onCheckedChange(!checked) }
            .padding(horizontal = 20.dp, vertical = if (description != null) 12.dp else 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = label,
                fontSize = 16.sp,
                color = QQColors.TextPrimary
            )
            if (description != null) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = description,
                    fontSize = 12.sp,
                    color = QQColors.TextSecondary
                )
            }
        }
        Switch(
            enabled = enabled,
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.White,
                checkedTrackColor = QQColors.Primary,
                uncheckedThumbColor = Color.White,
                uncheckedTrackColor = Color(0xFFCCCCCC)
            )
        )
    }
}

@Composable
private fun NotificationNavItem(
    label: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            fontSize = 16.sp,
            color = QQColors.TextPrimary,
            modifier = Modifier.weight(1f)
        )
        Icon(
            imageVector = Icons.Default.ChevronRight,
            contentDescription = null,
            tint = QQColors.TextSecondary,
            modifier = Modifier.size(20.dp)
        )
    }
}

@Composable
private fun NotificationItemDivider() {
    Divider(
        color = QQColors.Divider,
        modifier = Modifier.padding(start = 20.dp)
    )
}
