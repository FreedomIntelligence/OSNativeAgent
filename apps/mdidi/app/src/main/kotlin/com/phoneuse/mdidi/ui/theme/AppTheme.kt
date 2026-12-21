package com.phoneuse.mdidi.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

object AppColors {
    val Primary = Color(0xFFFF6B00)
    val PrimaryDark = Color(0xFFE55A00)
    val Background = Color(0xFFFFFFFF)
    val Surface = Color(0xFFF5F5F5)
    val TextPrimary = Color(0xFF333333)
    val TextSecondary = Color(0xFF999999)
    val Accent = Color(0xFFFF6B00)
    val Green = Color(0xFF00B578)
    val Red = Color(0xFFFF4D4F)
    val Divider = Color(0xFFEEEEEE)
    val MapBg = Color(0xFFECECE0)
    val SearchBarBg = Color(0xFFF5F5F5)
    val TagBg = Color(0xFFFFF3E8)
    val ProfileHeaderBg = Color(0xFF1A1A2E)
}

object AppDimens {
    val TopBarHeight = 48.dp
    val BottomTabHeight = 56.dp
    val ContentPadding = 16.dp
    val AvatarSize = 40.dp
    val SearchBarHeight = 44.dp
    val SearchBarRadius = 22.dp
    val ServiceIconSize = 40.dp
}

object AppTextStyles {
    val TitleSize = 17.sp
    val BodySize = 15.sp
    val CaptionSize = 12.sp
    val HeadlineSize = 24.sp
    val PriceSize = 20.sp
}

private val AppColorScheme = lightColorScheme(
    primary = AppColors.Primary,
    onPrimary = Color.White,
    background = AppColors.Background,
    surface = AppColors.Surface,
    onSurface = AppColors.TextPrimary,
)

@Composable
fun AppTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = AppColorScheme,
        content = content
    )
}
