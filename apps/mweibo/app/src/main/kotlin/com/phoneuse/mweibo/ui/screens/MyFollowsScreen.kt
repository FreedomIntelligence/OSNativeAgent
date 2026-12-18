package com.phoneuse.mweibo.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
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
import com.phoneuse.mweibo.data.*
import com.phoneuse.mweibo.ui.theme.WeiboColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MyFollowsScreen(navController: NavController) {
    val context = LocalContext.current
    val db = remember { WeiboDatabase(context) }
    var refreshKey by remember { mutableStateOf(0) }

    LaunchedEffect(Unit) { refreshKey++ }

    val follows = remember(refreshKey) { db.getFollows() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("我的关注") },
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "返回")
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(modifier = Modifier.fillMaxSize().padding(padding)) {
            items(follows) { follow ->
                val user = SeedLoader.getUser(context, follow.userId)
                if (user != null) {
                    Row(
                        modifier = Modifier.fillMaxWidth()
                            .clickable { navController.navigate("user/${user.id}") }
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(modifier = Modifier.size(48.dp).clip(CircleShape).background(Color(0xFFE0E0E0)),
                            contentAlignment = Alignment.Center) {
                            Text(user.nickname.take(1), fontSize = 18.sp)
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(user.nickname, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                                if (user.isVerified) {
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Icon(Icons.Default.Verified, contentDescription = "V",
                                        tint = WeiboColors.VerifiedOrange, modifier = Modifier.size(16.dp))
                                }
                            }
                            Text(user.bio, fontSize = 13.sp, color = WeiboColors.TextSecondary, maxLines = 1)
                        }
                        Text("已关注", fontSize = 13.sp, color = WeiboColors.TextSecondary)
                    }
                    Divider(color = WeiboColors.Divider)
                }
            }

            if (follows.isEmpty()) {
                item {
                    Box(modifier = Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                        Text("暂无关注", color = WeiboColors.TextSecondary)
                    }
                }
            }
        }
    }
}
