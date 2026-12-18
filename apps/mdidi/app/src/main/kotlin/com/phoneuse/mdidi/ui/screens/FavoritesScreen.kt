package com.phoneuse.mdidi.ui.screens

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import com.phoneuse.mdidi.data.AppDatabase
import com.phoneuse.mdidi.data.SeedLoader
import com.phoneuse.mdidi.ui.theme.AppColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FavoritesScreen(navController: NavController) {
    val context = LocalContext.current
    val db = remember { AppDatabase(context) }
    var favorites by remember { mutableStateOf(db.getFavorites()) }
    val allLocations = remember { SeedLoader.getLocations(context) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("我的收藏") },
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.White)
            )
        }
    ) { padding ->
        if (favorites.isEmpty()) {
            Column(
                modifier = Modifier.padding(padding).fillMaxSize(),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(Icons.Filled.FavoriteBorder, contentDescription = null,
                    modifier = Modifier.size(64.dp), tint = AppColors.TextSecondary)
                Spacer(modifier = Modifier.height(12.dp))
                Text("暂无收藏的地点", color = AppColors.TextSecondary, fontSize = 15.sp)
                Spacer(modifier = Modifier.height(8.dp))
                Text("在搜索结果中长按地点可收藏", color = AppColors.TextSecondary, fontSize = 13.sp)
            }
        } else {
            LazyColumn(modifier = Modifier.padding(padding)) {
                items(favorites) { fav ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { navController.navigate("vehicle_selection/${fav.locationId}") }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Filled.Favorite, contentDescription = null,
                            tint = AppColors.Red, modifier = Modifier.size(20.dp))
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(fav.locationName, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                            Text(fav.locationAddress, fontSize = 12.sp, color = AppColors.TextSecondary)
                        }
                        IconButton(onClick = {
                            db.removeFavorite(fav.locationId)
                            favorites = db.getFavorites()
                        }) {
                            Icon(Icons.Filled.Delete, contentDescription = "删除",
                                tint = AppColors.TextSecondary, modifier = Modifier.size(20.dp))
                        }
                    }
                    Divider(color = AppColors.Divider, modifier = Modifier.padding(start = 48.dp))
                }
            }
        }
    }
}
