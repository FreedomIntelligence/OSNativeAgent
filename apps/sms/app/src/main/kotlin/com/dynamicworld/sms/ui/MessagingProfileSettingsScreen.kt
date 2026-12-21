package com.dynamicworld.sms.ui

import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.PrivacyTip
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.dynamicworld.designsystem.WorldAppHeader
import com.dynamicworld.designsystem.WorldSectionHeader
import com.dynamicworld.designsystem.WorldStatusPill
import com.dynamicworld.designsystem.WorldStatusTone
import com.dynamicworld.designsystem.WorldSurfaceCard

@Composable
fun MessagingProfileSettingsScreen(
    messageCount: Int,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val preferences = remember(context) { context.getSharedPreferences("messaging_profile", Context.MODE_PRIVATE) }
    var linkPreviews by remember { mutableStateOf(preferences.getBoolean("link_previews", true)) }
    var readReceipts by remember { mutableStateOf(preferences.getBoolean("read_receipts", true)) }
    var blockedCount by remember { mutableStateOf(preferences.getInt("blocked_count", 0)) }
    LazyColumn(
        modifier = Modifier.fillMaxSize().testTag("screen_messaging_profile_settings"),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack, modifier = Modifier.testTag("btn_messaging_profile_back")) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                }
                WorldAppHeader(
                    eyebrow = "Messages",
                    title = "Profile and privacy",
                    subtitle = "Conversation preferences stored on this device.",
                    modifier = Modifier.weight(1f),
                )
            }
        }
        item { WorldSectionHeader("Conversation privacy") }
        item {
            SettingSwitch(
                icon = Icons.Default.PrivacyTip,
                title = "Link previews",
                detail = "Show a preview before a link is sent. This does not fetch links in the background.",
                checked = linkPreviews,
                tag = "setting_link_previews",
                onCheckedChange = {
                    linkPreviews = it
                    preferences.edit().putBoolean("link_previews", it).apply()
                },
            )
        }
        item {
            SettingSwitch(
                icon = Icons.Default.PrivacyTip,
                title = "Read receipts",
                detail = "Store the read state locally for supported benchmark conversations.",
                checked = readReceipts,
                tag = "setting_read_receipts",
                onCheckedChange = {
                    readReceipts = it
                    preferences.edit().putBoolean("read_receipts", it).apply()
                },
            )
        }
        item { WorldSectionHeader("Blocked senders") }
        item {
            WorldSurfaceCard(Modifier.fillMaxWidth().testTag("blocked_senders_card")) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Block, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text("Blocked senders", fontWeight = FontWeight.SemiBold)
                        Text("${blockedCount} local entries", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    WorldStatusPill(if (blockedCount == 0) "None" else "Active", if (blockedCount == 0) WorldStatusTone.NEUTRAL else WorldStatusTone.WARNING)
                }
                OutlinedButton(
                    onClick = {
                        blockedCount = 0
                        preferences.edit().putInt("blocked_count", 0).apply()
                    },
                    enabled = blockedCount > 0,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp).testTag("btn_clear_blocked_senders"),
                ) { Text("Clear local list") }
            }
        }
        item { WorldSectionHeader("Storage and system controls") }
        item {
            WorldSurfaceCard(Modifier.fillMaxWidth().testTag("messaging_storage_card")) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Storage, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text("Message storage", fontWeight = FontWeight.SemiBold)
                        Text("${messageCount} messages in the canonical local store", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        item {
            WorldSurfaceCard(Modifier.fillMaxWidth().testTag("messaging_notifications_boundary")) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Notifications, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text("Android notifications", fontWeight = FontWeight.SemiBold)
                        Text("Notification permission and channels are owned by Android.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                OutlinedButton(
                    onClick = { context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)) },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp).testTag("btn_profile_notifications"),
                ) { Text("Open Android notification settings") }
            }
        }
    }
}

@Composable
private fun SettingSwitch(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    detail: String,
    checked: Boolean,
    tag: String,
    onCheckedChange: (Boolean) -> Unit,
) {
    WorldSurfaceCard(Modifier.fillMaxWidth().testTag(tag)) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text(title, fontWeight = FontWeight.SemiBold)
                Text(detail, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(checked = checked, onCheckedChange = onCheckedChange)
        }
    }
}
