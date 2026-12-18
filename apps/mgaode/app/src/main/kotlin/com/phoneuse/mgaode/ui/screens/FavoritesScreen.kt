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
fun FavoritesScreen(navController: NavController) {
    val context = LocalContext.current
    val db = remember { GaodeDatabase(context) }
    var favorites by remember { mutableStateOf(db.getFavorites()) }

    Column(modifier = Modifier.fillMaxSize().background(Color.White)) {
        TopAppBar(
            title = { Text("我的收藏") },
            navigationIcon = {
                IconButton(onClick = { navController.popBackStack() }) {
                    Icon(Icons.Default.ArrowBack, "返回")
                }
            }
        )

        if (favorites.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.Default.StarBorder, null, modifier = Modifier.size(48.dp), tint = Color(0xFFCCCCCC))
                    Spacer(modifier = Modifier.height(8.dp))
                    Text("暂无收藏", color = Color(0xFF999999))
                    Text("去探索并收藏感兴趣的地点吧", fontSize = 12.sp, color = Color(0xFFBBBBBB))
                }
            }
        } else {
            Text(
                "共${favorites.size}个收藏",
                modifier = Modifier.padding(16.dp, 8.dp),
                fontSize = 13.sp, color = Color(0xFF999999)
            )
            LazyColumn {
                items(favorites) { fav ->
                    val poiId = fav["poi_id"] as Int
                    val poiName = fav["poi_name"] as String
                    val poiCategory = fav["poi_category"] as String
                    val createdAt = fav["created_at"] as String

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { navController.navigate("poi/$poiId") }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = Color(0xFFFFF3E0),
                            modifier = Modifier.size(40.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(Icons.Default.Star, null, tint = Color(0xFFFFB300), modifier = Modifier.size(20.dp))
                            }
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(poiName, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                            Text("$poiCategory · $createdAt", fontSize = 12.sp, color = Color(0xFF999999))
                        }
                        IconButton(onClick = {
                            db.removeFavorite(poiId)
                            favorites = db.getFavorites()
                        }) {
                            Icon(Icons.Default.Delete, "删除", tint = Color(0xFF999999))
                        }
                    }
                    Divider(modifier = Modifier.padding(start = 68.dp))
                }
            }
        }
    }
}
