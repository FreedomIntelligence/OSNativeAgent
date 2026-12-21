package com.dynamicworld.payment

import android.Manifest
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.CreditCard
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Security
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.dynamicworld.designsystem.WorldStatusPill
import com.dynamicworld.designsystem.WorldStatusTone
import com.dynamicworld.designsystem.WorldSurfaceCard
import com.dynamicworld.payment.database.entities.PaymentMethod

@Composable
fun WalletSettingsScreen(methods: List<PaymentMethod>, onNavigateBack: () -> Unit, onMethod: (PaymentMethod) -> Unit = {}) {
    val context = LocalContext.current
    val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
    val deviceSecure = keyguard.isDeviceSecure
    val notifications = Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    Scaffold(
        modifier = Modifier.testTag("screen_wallet_settings"),
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            Surface(color = MaterialTheme.colorScheme.surface, shadowElevation = 1.dp, modifier = Modifier.statusBarsPadding()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onNavigateBack, modifier = Modifier.testTag("btn_wallet_settings_back")) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                    Text("Wallet settings", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                }
            }
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                WorldSurfaceCard(Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(17.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(54.dp).background(Color(0xFF163C32), RoundedCornerShape(16.dp)), contentAlignment = Alignment.Center) {
                            Icon(Icons.Default.Security, contentDescription = null, tint = Color.White)
                        }
                        Spacer(Modifier.size(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text("Payment security", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            Text(
                                if (deviceSecure) "Protected by the Android device lock" else "Set a device lock before using saved methods",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        WorldStatusPill(if (deviceSecure) "Protected" else "Action needed", if (deviceSecure) WorldStatusTone.SUCCESS else WorldStatusTone.WARNING)
                    }
                }
            }
            item { Text("Payment methods", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold) }
            if (methods.isEmpty()) {
                item {
                    WorldSurfaceCard(Modifier.fillMaxWidth()) {
                        Text("No saved payment methods", modifier = Modifier.padding(18.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            } else {
                items(methods, key = { it.method_id }) { method ->
                    WorldSurfaceCard(Modifier.fillMaxWidth().testTag("wallet_method_${method.method_id}").clickable { onMethod(method) }) {
                        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                Modifier.size(width = 66.dp, height = 44.dp).background(methodColor(method), RoundedCornerShape(10.dp)),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(method.type.uppercase(), color = Color.White, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                            }
                            Spacer(Modifier.size(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(method.label.ifBlank { "Payment card" }, fontWeight = FontWeight.SemiBold)
                                Text("•••• ${method.card_last4}", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (method.is_default) WorldStatusPill("Default", WorldStatusTone.SUCCESS)
                        }
                    }
                }
            }
            item { Text("Android protection", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold) }
            item {
                WalletSettingRow(
                    icon = Icons.Default.Lock,
                    title = "Screen lock",
                    detail = if (deviceSecure) "PIN, pattern or biometric credential is configured" else "No secure device credential is configured",
                    status = if (deviceSecure) "On" else "Off",
                    tone = if (deviceSecure) WorldStatusTone.SUCCESS else WorldStatusTone.WARNING,
                    tag = "wallet_setting_device_lock",
                    onClick = { context.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS)) },
                )
            }
            item {
                WalletSettingRow(
                    icon = Icons.Default.Notifications,
                    title = "Payment notifications",
                    detail = if (notifications) "Receipts, failures and refunds may alert you" else "Payment alerts are disabled",
                    status = if (notifications) "Allowed" else "Blocked",
                    tone = if (notifications) WorldStatusTone.SUCCESS else WorldStatusTone.WARNING,
                    tag = "wallet_setting_notifications",
                    onClick = { context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)) },
                )
            }
            item {
                WorldSurfaceCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.CreditCard, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.size(10.dp))
                            Text("Trusted checkout sources", fontWeight = FontWeight.Bold)
                        }
                        Text(
                            "Only signature-authorized DynamicWorld Shopping, Food, Hotel and Ticket apps can create checkout requests. Every charge still requires visible confirmation.",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun WalletSettingRow(
    icon: ImageVector,
    title: String,
    detail: String,
    status: String,
    tone: WorldStatusTone,
    tag: String,
    onClick: () -> Unit,
) {
    Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxWidth().testTag(tag), onClick = onClick) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.size(12.dp))
            Column(Modifier.weight(1f)) {
                Text(title, fontWeight = FontWeight.SemiBold)
                Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            WorldStatusPill(status, tone)
            Spacer(Modifier.size(5.dp))
            Icon(Icons.Default.ChevronRight, contentDescription = null, modifier = Modifier.size(18.dp))
        }
    }
}

private fun methodColor(method: PaymentMethod): Color = when (method.type.lowercase()) {
    "visa" -> Color(0xFF20419A)
    "mastercard" -> Color(0xFF9C2F2B)
    else -> Color(0xFF163C32)
}
