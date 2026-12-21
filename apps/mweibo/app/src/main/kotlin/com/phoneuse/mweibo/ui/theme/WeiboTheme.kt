package com.phoneuse.mweibo.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object WeiboColors {
    val Primary = Color(0xFFFF8200)
    val PrimaryDark = Color(0xFFE65100)
    val Background = Color(0xFFFFFFFF)
    val Surface = Color(0xFFF7F7F7)
    val TextPrimary = Color(0xFF333333)
    val TextSecondary = Color(0xFF999999)
    val Divider = Color(0xFFEEEEEE)
    val LikeRed = Color(0xFFFF4D4F)
    val FollowOrange = Color(0xFFFF8200)
    val HotTag = Color(0xFFFF4D4F)
    val NewTag = Color(0xFFFF8200)
    val BoilTag = Color(0xFFFF2442)
    val VerifiedOrange = Color(0xFFFF8200)
}

private val WeiboLightColorScheme = lightColorScheme(
    primary = WeiboColors.Primary,
    onPrimary = Color.White,
    background = WeiboColors.Background,
    surface = WeiboColors.Surface,
    onBackground = WeiboColors.TextPrimary,
    onSurface = WeiboColors.TextPrimary,
    outline = WeiboColors.Divider
)

@Composable
fun WeiboTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = WeiboLightColorScheme,
        content = content
    )
}
