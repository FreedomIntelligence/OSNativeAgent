package com.dynamicworld.smarthome.ui.theme

import androidx.compose.runtime.Composable
import com.dynamicworld.designsystem.WorldAppKind
import com.dynamicworld.designsystem.WorldTheme

@Composable
fun SmartHomeTheme(
    content: @Composable () -> Unit
) {
    WorldTheme(WorldAppKind.HOME, content)
}
