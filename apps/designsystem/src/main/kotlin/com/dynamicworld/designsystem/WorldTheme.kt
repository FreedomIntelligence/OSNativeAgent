package com.dynamicworld.designsystem

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

enum class WorldAppKind {
    COMMERCE,
    TRAVEL,
    HEALTH,
    HOME,
    COMMUNICATION,
    PRODUCTIVITY,
}

private val Ink = Color(0xFF18212F)
private val MutedInk = Color(0xFF5B6472)
private val Canvas = Color(0xFFF7F8FA)
private val Surface = Color(0xFFFFFFFF)
private val Outline = Color(0xFFDDE1E7)

private fun colorScheme(kind: WorldAppKind) = when (kind) {
    WorldAppKind.COMMERCE -> lightColorScheme(
        primary = Color(0xFF0B6B4F),
        onPrimary = Color.White,
        primaryContainer = Color(0xFFD5F4E5),
        onPrimaryContainer = Color(0xFF003829),
        secondary = Color(0xFF9A5B13),
        secondaryContainer = Color(0xFFFFDDB5),
    )

    WorldAppKind.TRAVEL -> lightColorScheme(
        primary = Color(0xFF1459A6),
        onPrimary = Color.White,
        primaryContainer = Color(0xFFD7E7FF),
        onPrimaryContainer = Color(0xFF001B3E),
        secondary = Color(0xFF6D5D00),
        secondaryContainer = Color(0xFFFFE16B),
    )

    WorldAppKind.HEALTH -> lightColorScheme(
        primary = Color(0xFFB3264A),
        onPrimary = Color.White,
        primaryContainer = Color(0xFFFFD9E0),
        onPrimaryContainer = Color(0xFF3F0015),
        secondary = Color(0xFF41618A),
        secondaryContainer = Color(0xFFD4E3FF),
    )

    WorldAppKind.HOME -> lightColorScheme(
        primary = Color(0xFF4B5E18),
        onPrimary = Color.White,
        primaryContainer = Color(0xFFCCEC8F),
        onPrimaryContainer = Color(0xFF121F00),
        secondary = Color(0xFF65558F),
        secondaryContainer = Color(0xFFEADDFF),
    )

    WorldAppKind.COMMUNICATION -> lightColorScheme(
        primary = Color(0xFF4E4CC8),
        onPrimary = Color.White,
        primaryContainer = Color(0xFFE2E0FF),
        onPrimaryContainer = Color(0xFF09006B),
        secondary = Color(0xFF006874),
        secondaryContainer = Color(0xFF97F0FF),
    )

    WorldAppKind.PRODUCTIVITY -> lightColorScheme(
        primary = Color(0xFF405F91),
        onPrimary = Color.White,
        primaryContainer = Color(0xFFD6E3FF),
        onPrimaryContainer = Color(0xFF001B3E),
        secondary = Color(0xFF755A00),
        secondaryContainer = Color(0xFFFFE081),
    )
}.copy(
    background = Canvas,
    onBackground = Ink,
    surface = Surface,
    onSurface = Ink,
    surfaceVariant = Color(0xFFF0F2F5),
    onSurfaceVariant = MutedInk,
    outline = Outline,
    error = Color(0xFFBA1A1A),
)

private val WorldTypography = Typography(
    displaySmall = TextStyle(fontSize = 32.sp, lineHeight = 38.sp, fontWeight = FontWeight.Bold),
    headlineLarge = TextStyle(fontSize = 27.sp, lineHeight = 34.sp, fontWeight = FontWeight.Bold),
    headlineMedium = TextStyle(fontSize = 23.sp, lineHeight = 29.sp, fontWeight = FontWeight.Bold),
    titleLarge = TextStyle(fontSize = 20.sp, lineHeight = 26.sp, fontWeight = FontWeight.SemiBold),
    titleMedium = TextStyle(fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold),
    bodyLarge = TextStyle(fontSize = 16.sp, lineHeight = 24.sp, fontWeight = FontWeight.Normal),
    bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Normal),
    labelLarge = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold),
    labelMedium = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.SemiBold),
)

@Composable
fun WorldTheme(
    kind: WorldAppKind,
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = colorScheme(kind),
        typography = WorldTypography,
        content = content,
    )
}
