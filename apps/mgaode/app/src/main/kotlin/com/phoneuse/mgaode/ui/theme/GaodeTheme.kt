package com.phoneuse.mgaode.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val GaodeColorScheme = lightColorScheme(
    primary = Color(0xFF2D7CF6),
    onPrimary = Color.White,
    secondary = Color(0xFF00B67A),
    tertiary = Color(0xFFFF6633),
    background = Color(0xFFF5F5F5),
    surface = Color.White,
    onBackground = Color(0xFF333333),
    onSurface = Color(0xFF333333)
)

@Composable
fun GaodeTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = GaodeColorScheme,
        content = content
    )
}
