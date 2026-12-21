package com.phoneuse.mgaode.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.PersonSearch
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FollowsScreen(navController: NavController, initialTab: Int = 0) {
    var selectedTab by remember { mutableStateOf(initialTab) }
    val tabs = listOf("关注", "粉丝", "推荐")

    Scaffold(
        topBar = {
            Column {
                TopAppBar(
                    title = {},
                    navigationIcon = {
                        IconButton(onClick = { navController.popBackStack() }) {
                            Icon(Icons.Default.ArrowBack, "返回")
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.White)
                )
                TabRow(
                    selectedTabIndex = selectedTab,
                    containerColor = Color.White,
                    contentColor = Color(0xFF2D7CF6)
                ) {
                    tabs.forEachIndexed { index, title ->
                        Tab(
                            selected = selectedTab == index,
                            onClick = { selectedTab = index },
                            text = {
                                Text(
                                    title,
                                    fontWeight = if (selectedTab == index) FontWeight.Bold else FontWeight.Normal,
                                    fontSize = 15.sp
                                )
                            }
                        )
                    }
                }
            }
        }
    ) { padding ->
        Box(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentAlignment = Alignment.Center
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(
                    Icons.Default.PersonSearch,
                    contentDescription = null,
                    modifier = Modifier.size(64.dp),
                    tint = Color(0xFFCCCCCC)
                )
                Spacer(modifier = Modifier.height(16.dp))
                Text(
                    when (selectedTab) {
                        0 -> "你还没有关注的人"
                        1 -> "暂时还没有粉丝"
                        else -> "暂无推荐"
                    },
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Medium,
                    color = Color(0xFF333333)
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    when (selectedTab) {
                        0 -> "快去寻找有趣的人吧～"
                        1 -> "分享更多精彩内容吸引粉丝"
                        else -> "稍后再来看看"
                    },
                    fontSize = 13.sp,
                    color = Color(0xFF999999)
                )
            }
        }
    }
}
