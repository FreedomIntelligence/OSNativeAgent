package com.phoneuse.mgaode.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

data class TabItem(val label: String, val icon: ImageVector, val route: String)

val TABS = listOf(
    TabItem("首页", Icons.Default.Navigation, "home"),
    TabItem("探索", Icons.Default.Explore, "explore"),
    TabItem("打车", Icons.Default.LocalTaxi, "taxi"),
    TabItem("我的", Icons.Default.Person, "profile")
)

@Composable
fun GaodeBottomTab(currentRoute: String?, onTabSelected: (String) -> Unit) {
    NavigationBar(
        containerColor = Color.White,
        tonalElevation = 8.dp
    ) {
        TABS.forEach { tab ->
            val selected = currentRoute == tab.route
            NavigationBarItem(
                selected = selected,
                onClick = { onTabSelected(tab.route) },
                icon = {
                    Icon(
                        tab.icon,
                        contentDescription = tab.label,
                        tint = if (selected) Color(0xFF2D7CF6) else Color(0xFF999999)
                    )
                },
                label = {
                    Text(
                        tab.label,
                        fontSize = 11.sp,
                        color = if (selected) Color(0xFF2D7CF6) else Color(0xFF999999)
                    )
                }
            )
        }
    }
}
