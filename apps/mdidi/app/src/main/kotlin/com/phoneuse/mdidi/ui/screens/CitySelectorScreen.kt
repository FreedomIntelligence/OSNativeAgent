package com.phoneuse.mdidi.ui.screens

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import com.phoneuse.mdidi.data.SeedLoader
import com.phoneuse.mdidi.ui.theme.AppColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CitySelectorScreen(navController: NavController) {
    val context = LocalContext.current
    val cities = remember { SeedLoader.getCities(context) }
    val hotCities = remember { cities.filter { it.isHot } }
    val allCities = remember { cities.sortedBy { it.name } }
    var selectedTab by remember { mutableStateOf(0) }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                title = {
                    Row {
                        listOf("国内(含港澳台)", "海外").forEachIndexed { i, label ->
                            Text(
                                label, fontSize = 15.sp,
                                fontWeight = if (selectedTab == i) FontWeight.Bold else FontWeight.Normal,
                                color = if (selectedTab == i) AppColors.TextPrimary else AppColors.TextSecondary,
                                modifier = Modifier
                                    .clickable { selectedTab = i }
                                    .padding(horizontal = 8.dp)
                            )
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.White)
            )
        }
    ) { padding ->
        LazyColumn(modifier = Modifier.padding(padding).fillMaxSize()) {
            // Search bar
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(AppColors.SearchBarBg)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Filled.Search, contentDescription = null,
                        tint = AppColors.TextSecondary, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("请输入出发城市", fontSize = 14.sp, color = AppColors.TextSecondary)
                }
            }

            // Current city
            item {
                Row(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                    Text("定位/历史城市", fontSize = 13.sp, color = AppColors.TextSecondary)
                }
            }
            item {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        "北京市", fontSize = 14.sp, color = AppColors.Primary,
                        modifier = Modifier
                            .clip(RoundedCornerShape(16.dp))
                            .border(1.dp, AppColors.Primary, RoundedCornerShape(16.dp))
                            .clickable {
                                navController.previousBackStackEntry?.savedStateHandle?.set("selected_city", "北京")
                                navController.popBackStack()
                            }
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    )
                }
            }

            // Hot cities
            item {
                Spacer(modifier = Modifier.height(12.dp))
                Text("热门城市", fontSize = 13.sp, color = AppColors.TextSecondary,
                    modifier = Modifier.padding(horizontal = 16.dp))
                Spacer(modifier = Modifier.height(8.dp))
            }
            item {
                FlowRow(modifier = Modifier.padding(horizontal = 16.dp)) {
                    hotCities.forEach { city ->
                        Text(
                            city.name, fontSize = 14.sp,
                            modifier = Modifier
                                .padding(end = 8.dp, bottom = 8.dp)
                                .clip(RoundedCornerShape(16.dp))
                                .border(1.dp, AppColors.Divider, RoundedCornerShape(16.dp))
                                .clickable {
                                    navController.previousBackStackEntry?.savedStateHandle?.set("selected_city", city.name.removeSuffix("市"))
                                    navController.popBackStack()
                                }
                                .padding(horizontal = 16.dp, vertical = 8.dp)
                        )
                    }
                }
            }

            // All cities
            item {
                Spacer(modifier = Modifier.height(12.dp))
                Divider(color = AppColors.Divider)
            }
            items(allCities) { city ->
                Text(
                    city.name, fontSize = 15.sp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            navController.previousBackStackEntry?.savedStateHandle?.set("selected_city", city.name.removeSuffix("市"))
                            navController.popBackStack()
                        }
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                )
                Divider(color = AppColors.Divider, modifier = Modifier.padding(start = 16.dp))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FlowRow(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    androidx.compose.foundation.layout.FlowRow(modifier = modifier, content = { content() })
}
