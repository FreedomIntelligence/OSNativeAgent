package com.phoneuse.mgaode.ui.screens

import androidx.compose.foundation.*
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import com.phoneuse.mgaode.data.GaodeDatabase

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MyReviewsScreen(navController: NavController) {
    val context = LocalContext.current
    val db = remember { GaodeDatabase(context) }
    val reviews = remember { db.getMyReviews() }

    Column(modifier = Modifier.fillMaxSize().background(Color.White)) {
        TopAppBar(
            title = { Text("我的评价") },
            navigationIcon = {
                IconButton(onClick = { navController.popBackStack() }) {
                    Icon(Icons.Default.ArrowBack, "返回")
                }
            }
        )

        if (reviews.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.Default.RateReview, null, modifier = Modifier.size(48.dp), tint = Color(0xFFCCCCCC))
                    Spacer(modifier = Modifier.height(8.dp))
                    Text("暂无评价", color = Color(0xFF999999))
                    Text("去探索并评价地点吧", fontSize = 12.sp, color = Color(0xFFBBBBBB))
                }
            }
        } else {
            Text(
                "共${reviews.size}条评价",
                modifier = Modifier.padding(16.dp, 8.dp),
                fontSize = 13.sp, color = Color(0xFF999999)
            )
            LazyColumn {
                items(reviews) { review ->
                    val poiId = review["poi_id"] as Int
                    val poiName = review["poi_name"] as String
                    val content = review["content"] as String
                    val rating = review["rating"] as Int
                    val createdAt = review["created_at"] as String

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { navController.navigate("poi/$poiId") }
                            .padding(horizontal = 16.dp, vertical = 12.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(poiName, fontSize = 15.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                            Text(createdAt, fontSize = 12.sp, color = Color(0xFF999999))
                        }
                        Row(modifier = Modifier.padding(vertical = 4.dp)) {
                            repeat(5) { i ->
                                Icon(
                                    Icons.Default.Star,
                                    null,
                                    tint = if (i < rating) Color(0xFFFF9800) else Color(0xFFE0E0E0),
                                    modifier = Modifier.size(14.dp)
                                )
                            }
                        }
                        Text(content, fontSize = 14.sp, color = Color(0xFF333333))
                    }
                    Divider(modifier = Modifier.padding(start = 16.dp))
                }
            }
        }
    }
}
