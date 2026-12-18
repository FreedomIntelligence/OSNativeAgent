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
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import com.phoneuse.mgaode.data.GaodeDatabase
import com.phoneuse.mgaode.data.Hotel
import com.phoneuse.mgaode.data.SeedLoader
import com.phoneuse.mgaode.data.WorldBus

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HotelListScreen(navController: NavController, city: String = "") {
    val context = LocalContext.current
    val db = remember { GaodeDatabase(context) }
    // DMW C1: re-read the baseline from sqlite when RESET bumps WorldBus.
    val worldVersion by WorldBus.version.collectAsState()
    val allHotels = remember(worldVersion) { SeedLoader.getHotels(context) }
    val hotels = if (city.isNotEmpty()) allHotels.filter { it.city.contains(city) } else allHotels
    var sortBy by remember { mutableStateOf("推荐") }

    Column(modifier = Modifier.fillMaxSize().background(Color(0xFFF5F5F5))) {
        TopAppBar(
            title = {
                Text(if (city.isNotEmpty()) "$city · 酒店" else "订酒店", fontSize = 16.sp)
            },
            navigationIcon = {
                IconButton(onClick = { navController.popBackStack() }) {
                    Icon(Icons.Default.ArrowBack, "返回")
                }
            },
            actions = {
                IconButton(onClick = { navController.navigate("search") }) {
                    Icon(Icons.Default.Search, "搜索")
                }
            }
        )

        // Filter bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color.White)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            listOf("附近", "推荐", "价格", "评分").forEach { filter ->
                FilterChip(
                    selected = sortBy == filter,
                    onClick = { sortBy = filter },
                    label = { Text(filter, fontSize = 12.sp) }
                )
            }
        }

        if (hotels.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("暂无酒店数据", color = Color(0xFF999999))
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(vertical = 8.dp)
            ) {
                items(hotels) { hotel ->
                    HotelCard(hotel = hotel, onFavorite = {
                        db.addFavorite(hotel.id + 1000, hotel.name, "酒店")
                        db.logEvent("favorite_hotel", "hotel", hotel.id, hotel.name)
                    })
                }
            }
        }
    }
}

@Composable
private fun HotelCard(hotel: Hotel, onFavorite: () -> Unit) {
    Surface(
        color = Color.White,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(modifier = Modifier.padding(12.dp)) {
            // Hotel image placeholder
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = Color(0xFFE3F2FD),
                modifier = Modifier.size(100.dp, 80.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(Icons.Default.Hotel, null, tint = Color(0xFF2196F3), modifier = Modifier.size(32.dp))
                }
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(hotel.name, fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Spacer(modifier = Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Surface(
                        shape = RoundedCornerShape(4.dp),
                        color = if (hotel.rating >= 4.5) Color(0xFFFF9800) else Color(0xFF4CAF50)
                    ) {
                        Text(
                            "${hotel.rating}",
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            fontSize = 12.sp, color = Color.White, fontWeight = FontWeight.Bold
                        )
                    }
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(hotel.ratingText, fontSize = 12.sp, color = Color(0xFFFF9800))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("${hotel.reviewCount}条评价", fontSize = 12.sp, color = Color(0xFF999999))
                }
                Spacer(modifier = Modifier.height(2.dp))
                Text(hotel.type, fontSize = 12.sp, color = Color(0xFF999999))
                if (hotel.tags.isNotEmpty()) {
                    Row(
                        modifier = Modifier.padding(top = 2.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        hotel.tags.take(2).forEach { tag ->
                            Surface(
                                shape = RoundedCornerShape(2.dp),
                                color = Color(0xFFFFF3E0)
                            ) {
                                Text(
                                    tag, modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
                                    fontSize = 10.sp, color = Color(0xFFFF9800)
                                )
                            }
                        }
                    }
                }
            }
            Column(horizontalAlignment = Alignment.End) {
                Row(verticalAlignment = Alignment.Bottom) {
                    Text("¥", fontSize = 12.sp, color = Color(0xFFE53935))
                    Text("${hotel.price}", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Color(0xFFE53935))
                    Text("起", fontSize = 12.sp, color = Color(0xFF999999))
                }
                if (hotel.originalPrice > hotel.price) {
                    Text(
                        "¥${hotel.originalPrice}",
                        fontSize = 12.sp, color = Color(0xFFCCCCCC),
                        textDecoration = TextDecoration.LineThrough
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                IconButton(onClick = onFavorite, modifier = Modifier.size(24.dp)) {
                    Icon(Icons.Default.StarBorder, "收藏", tint = Color(0xFF999999), modifier = Modifier.size(20.dp))
                }
            }
        }
    }
}
