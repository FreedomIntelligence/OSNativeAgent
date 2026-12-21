package com.phoneuse.mqq.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

object QQColors {
    val Primary = Color(0xFF12B7F5)
    val PrimaryDark = Color(0xFF0099E5)
    val Background = Color(0xFFFFFFFF)
    val Surface = Color(0xFFF5F6FA)
    val TextPrimary = Color(0xFF333333)
    val TextSecondary = Color(0xFF999999)
    val Accent = Color(0xFF12B7F5)
    val Divider = Color(0xFFEEEEEE)
    val ChatBubbleSelf = Color(0xFF95EC69)
    val ChatBubbleOther = Color(0xFFFFFFFF)
    val UnreadBadge = Color(0xFFFF3B30)
    val OnlineGreen = Color(0xFF4CD964)
    val SearchBarBg = Color(0xFFF0F1F5)
    val TabSelected = Color(0xFF12B7F5)
    val TabUnselected = Color(0xFF999999)
}

private val QQColorScheme = lightColorScheme(
    primary = QQColors.Primary,
    onPrimary = Color.White,
    background = QQColors.Background,
    surface = QQColors.Surface,
    onSurface = QQColors.TextPrimary,
)

@Composable
fun AppTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = QQColorScheme,
        content = content
    )
}
