package com.phoneuse.mgaode.ui.screens

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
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
import com.phoneuse.mgaode.data.SeedLoader
import com.phoneuse.mgaode.data.WorldBus
import java.net.URLEncoder

private data class ExpCategory(val name: String, val icon: androidx.compose.ui.graphics.vector.ImageVector, val color: Color)

private val categories = listOf(
    ExpCategory("美食", Icons.Default.Restaurant, Color(0xFFFF9800)),
    ExpCategory("酒店", Icons.Default.Hotel, Color(0xFF9C27B0)),
    ExpCategory("景点", Icons.Default.Landscape, Color(0xFF4CAF50)),
    ExpCategory("购物", Icons.Default.ShoppingBag, Color(0xFFE91E63)),
    ExpCategory("加油站", Icons.Default.LocalGasStation, Color(0xFFFF5722)),
    ExpCategory("停车场", Icons.Default.LocalParking, Color(0xFF2196F3)),
    ExpCategory("医院", Icons.Default.LocalHospital, Color(0xFFF44336)),
    ExpCategory("超市", Icons.Default.Store, Color(0xFF009688))
)

private val rankings = listOf("景点榜" to "景点", "美食榜" to "餐饮", "酒店榜" to "酒店")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExploreScreen(navController: NavController) {
    val context = LocalContext.current
    // DMW C1: re-read the baseline from sqlite when RESET bumps WorldBus.
    val worldVersion by WorldBus.version.collectAsState()
    val allPOIs = remember(worldVersion) { SeedLoader.getPOIs(context) }

    Column(modifier = Modifier.fillMaxSize().background(Color(0xFFF5F5F5))) {
        // Top bar
        Surface(color = Color.White) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("探索", fontSize = 18.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                Surface(
                    modifier = Modifier.clickable { navController.navigate("search") },
                    shape = RoundedCornerShape(20.dp),
                    color = Color(0xFFF5F5F5)
                ) {
                    Row(modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
                        Icon(Icons.Default.Search, "搜索", tint = Color(0xFF999999), modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("在附近搜索", fontSize = 13.sp, color = Color(0xFF999999))
                    }
                }
            }
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Category grid
            item {
                Surface(color = Color.White) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceEvenly
                        ) {
                            categories.take(4).forEach { cat ->
                                Column(
                                    modifier = Modifier
                                        .clickable { navController.navigate("nearby/${cat.name}") }
                                        .padding(8.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally
                                ) {
                                    Surface(
                                        shape = RoundedCornerShape(12.dp),
                                        color = cat.color.copy(alpha = 0.1f),
                                        modifier = Modifier.size(48.dp)
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            Icon(cat.icon, cat.name, tint = cat.color, modifier = Modifier.size(24.dp))
                                        }
                                    }
                                    Spacer(modifier = Modifier.height(4.dp))
                                    Text(cat.name, fontSize = 12.sp)
                                }
                            }
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceEvenly
                        ) {
                            categories.drop(4).forEach { cat ->
                                Column(
                                    modifier = Modifier
                                        .clickable { navController.navigate("nearby/${cat.name}") }
                                        .padding(8.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally
                                ) {
                                    Surface(
                                        shape = RoundedCornerShape(12.dp),
                                        color = cat.color.copy(alpha = 0.1f),
                                        modifier = Modifier.size(48.dp)
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            Icon(cat.icon, cat.name, tint = cat.color, modifier = Modifier.size(24.dp))
                                        }
                                    }
                                    Spacer(modifier = Modifier.height(4.dp))
                                    Text(cat.name, fontSize = 12.sp)
                                }
                            }
                        }
                    }
                }
            }

            // Rankings
            item {
                Surface(color = Color.White) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            items(rankings) { (rankName, category) ->
                                val rankPOIs = allPOIs.filter { it.category == category }
                                    .sortedByDescending { it.rating }
                                    .take(3)
                                Surface(
                                    modifier = Modifier
                                        .width(160.dp)
                                        .clickable { navController.navigate("nearby/$category") },
                                    shape = RoundedCornerShape(12.dp),
                                    color = when (category) {
                                        "景点" -> Color(0xFFE8F5E9)
                                        "餐饮" -> Color(0xFFFFF3E0)
                                        else -> Color(0xFFE3F2FD)
                                    }
                                ) {
                                    Column(modifier = Modifier.padding(12.dp)) {
                                        Text(rankName, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                                        Text("热门${category}", fontSize = 11.sp, color = Color(0xFF999999))
                                        Spacer(modifier = Modifier.height(8.dp))
                                        rankPOIs.forEachIndexed { idx, p ->
                                            Text(
                                                "${idx + 1}. ${p.name}",
                                                fontSize = 12.sp,
                                                maxLines = 1,
                                                modifier = Modifier.padding(vertical = 2.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Nearby recommended
            item {
                Surface(color = Color.White) {
                    Column(modifier = Modifier.padding(16.dp, 12.dp)) {
                        Text("附近推荐", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    }
                }
            }

            val nearbyPOIs = allPOIs.filter { it.category == "餐饮" || it.category == "购物" }.take(10)
            items(nearbyPOIs) { poi ->
                Surface(color = Color.White) {
                    POIResultItem(poi = poi, onClick = { navController.navigate("poi/${poi.id}") })
                }
            }

            item { Spacer(modifier = Modifier.height(16.dp)) }
        }
    }
}
