package com.phoneuse.mdidi.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.Divider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phoneuse.mdidi.ui.theme.AppColors

data class TabItem(val route: String, val label: String, val icon: ImageVector)

val TAB_ITEMS = listOf(
    TabItem("home", "首页", Icons.Filled.DirectionsCar),
    TabItem("driver_tab", "车主", Icons.Filled.CarRepair),
    TabItem("tickets_tab", "订票", Icons.Filled.AirplaneTicket),
    TabItem("delivery_tab", "送货", Icons.Filled.LocalShipping),
    TabItem("profile", "我的", Icons.Filled.Person)
)

val TAB_ROUTES = TAB_ITEMS.map { it.route }.toSet()

@Composable
fun DidiBottomTab(currentRoute: String, onTabSelected: (String) -> Unit) {
    Column {
        Divider(color = AppColors.Divider)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp)
                .background(Color.White),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            TAB_ITEMS.forEach { tab ->
                val selected = currentRoute == tab.route
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clickable { onTabSelected(tab.route) }
                        .padding(vertical = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(
                        imageVector = tab.icon,
                        contentDescription = tab.label,
                        modifier = Modifier.size(24.dp),
                        tint = if (selected) AppColors.Primary else AppColors.TextSecondary
                    )
                    Text(
                        text = tab.label,
                        fontSize = 10.sp,
                        color = if (selected) AppColors.Primary else AppColors.TextSecondary
                    )
                }
            }
        }
    }
}
