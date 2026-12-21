package com.phoneuse.mgaode.ui.screens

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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import com.phoneuse.mgaode.data.GaodeDatabase

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BrowseHistoryScreen(navController: NavController) {
    val context = LocalContext.current
    val db = remember { GaodeDatabase(context) }
    val history = remember { db.getBrowseHistory() }

    Column(modifier = Modifier.fillMaxSize().background(Color.White)) {
        TopAppBar(
            title = { Text("足迹") },
            navigationIcon = {
                IconButton(onClick = { navController.popBackStack() }) {
                    Icon(Icons.Default.ArrowBack, "返回")
                }
            }
        )

        if (history.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.Default.History, null, modifier = Modifier.size(48.dp), tint = Color(0xFFCCCCCC))
                    Spacer(modifier = Modifier.height(8.dp))
                    Text("暂无足迹", color = Color(0xFF999999))
                    Text("浏览地点后会自动记录", fontSize = 12.sp, color = Color(0xFFBBBBBB))
                }
            }
        } else {
            Text(
                "共${history.size}条记录",
                modifier = Modifier.padding(16.dp, 8.dp),
                fontSize = 13.sp, color = Color(0xFF999999)
            )
            LazyColumn {
                items(history) { item ->
                    val poiId = item["poi_id"] as Int
                    val poiName = item["poi_name"] as String
                    val poiCategory = item["poi_category"] as String
                    val createdAt = item["created_at"] as String

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { navController.navigate("poi/$poiId") }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = when (poiCategory) {
                                "餐饮" -> Color(0xFFFFF3E0)
                                "景点" -> Color(0xFFE8F5E9)
                                "酒店" -> Color(0xFFE3F2FD)
                                "购物" -> Color(0xFFF3E5F5)
                                else -> Color(0xFFF5F5F5)
                            },
                            modifier = Modifier.size(40.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    when (poiCategory) {
                                        "餐饮" -> Icons.Default.Restaurant
                                        "景点" -> Icons.Default.Landscape
                                        "酒店" -> Icons.Default.Hotel
                                        "购物" -> Icons.Default.ShoppingBag
                                        else -> Icons.Default.LocationOn
                                    },
                                    null,
                                    tint = when (poiCategory) {
                                        "餐饮" -> Color(0xFFFF9800)
                                        "景点" -> Color(0xFF4CAF50)
                                        "酒店" -> Color(0xFF2196F3)
                                        "购物" -> Color(0xFF9C27B0)
                                        else -> Color(0xFF607D8B)
                                    },
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(poiName, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                            Text("$poiCategory · $createdAt", fontSize = 12.sp, color = Color(0xFF999999))
                        }
                        Icon(Icons.Default.ChevronRight, null, tint = Color(0xFFCCCCCC), modifier = Modifier.size(20.dp))
                    }
                    Divider(modifier = Modifier.padding(start = 68.dp))
                }
            }
        }
    }
}
