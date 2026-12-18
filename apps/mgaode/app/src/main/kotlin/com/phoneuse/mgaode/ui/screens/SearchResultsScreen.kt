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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import com.phoneuse.mgaode.data.GeoPoint
import com.phoneuse.mgaode.data.LocationOrigin
import com.phoneuse.mgaode.data.MapLocation
import com.phoneuse.mgaode.data.MapQueryPolicy
import com.phoneuse.mgaode.data.POI
import com.phoneuse.mgaode.data.SeedLoader
import com.phoneuse.mgaode.data.WorldBus
import com.phoneuse.mgaode.ui.location.rememberMapLocation
import com.phoneuse.mgaode.ui.location.sourceLabel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SearchResultsScreen(navController: NavController, query: String, originOverride: GeoPoint? = null) {
    val context = LocalContext.current
    // DMW C1: re-read the baseline from sqlite when RESET bumps WorldBus.
    val worldVersion by WorldBus.version.collectAsState()
    val deviceLocation = rememberMapLocation(requestPermission = originOverride == null)
    val location = originOverride?.let {
        MapLocation(point = it, origin = LocationOrigin.GEO_DEEP_LINK)
    } ?: deviceLocation
    val candidates = remember(worldVersion, query) { SeedLoader.searchAll(context, query) }
    val results = remember(candidates, location.point) {
        MapQueryPolicy.rankByDistance(candidates, location.point)
    }

    Column(modifier = Modifier.fillMaxSize().background(Color.White)) {
        // Top bar
        TopAppBar(
            title = {
                Text(query, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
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

        if (results.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.Default.SearchOff, null, modifier = Modifier.size(48.dp), tint = Color(0xFFCCCCCC))
                    Spacer(modifier = Modifier.height(8.dp))
                    Text("未找到\"$query\"的相关结果", color = Color(0xFF999999))
                }
            }
        } else {
            Text(
                "按实际距离排序 · 共找到${results.size}个结果\n${location.sourceLabel()}",
                modifier = Modifier.padding(16.dp, 8.dp),
                fontSize = 13.sp, color = Color(0xFF999999)
            )
            LazyColumn {
                items(results, key = { it.poi.id }) { place ->
                    POIResultItem(
                        poi = place.poi,
                        distanceText = MapQueryPolicy.formatDistance(place.distanceMeters),
                        onClick = { navController.navigate("poi/${place.poi.id}") },
                    )
                }
            }
        }
    }
}

@Composable
fun POIResultItem(poi: POI, distanceText: String = poi.distance, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        // Category icon
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = when (poi.category) {
                "餐饮" -> Color(0xFFFFF3E0)
                "景点" -> Color(0xFFE8F5E9)
                "酒店" -> Color(0xFFE3F2FD)
                "加油站" -> Color(0xFFFCE4EC)
                "购物" -> Color(0xFFF3E5F5)
                else -> Color(0xFFF5F5F5)
            },
            modifier = Modifier.size(48.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    when (poi.category) {
                        "餐饮" -> Icons.Default.Restaurant
                        "景点" -> Icons.Default.Landscape
                        "酒店" -> Icons.Default.Hotel
                        "加油站" -> Icons.Default.LocalGasStation
                        "购物" -> Icons.Default.ShoppingBag
                        "医院" -> Icons.Default.LocalHospital
                        else -> Icons.Default.LocationOn
                    },
                    poi.category,
                    tint = when (poi.category) {
                        "餐饮" -> Color(0xFFFF9800)
                        "景点" -> Color(0xFF4CAF50)
                        "酒店" -> Color(0xFF2196F3)
                        "加油站" -> Color(0xFFE91E63)
                        "购物" -> Color(0xFF9C27B0)
                        "医院" -> Color(0xFFFF5722)
                        else -> Color(0xFF607D8B)
                    },
                    modifier = Modifier.size(24.dp)
                )
            }
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(poi.name, fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(modifier = Modifier.height(2.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(poi.subCategory, fontSize = 12.sp, color = Color(0xFF999999))
                if (poi.rating > 0) {
                    Text(" | ", fontSize = 12.sp, color = Color(0xFFDDDDDD))
                    Icon(Icons.Default.Star, null, tint = Color(0xFFFF9800), modifier = Modifier.size(14.dp))
                    Text("${poi.rating}", fontSize = 12.sp, color = Color(0xFFFF9800))
                    Text(" ${poi.reviewCount}条评价", fontSize = 12.sp, color = Color(0xFF999999))
                }
            }
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                poi.address,
                fontSize = 12.sp, color = Color(0xFF999999),
                maxLines = 1, overflow = TextOverflow.Ellipsis
            )
        }
        Column(
            horizontalAlignment = Alignment.End,
            modifier = Modifier.padding(start = 8.dp)
        ) {
            Text(distanceText, fontSize = 12.sp, color = Color(0xFF2D7CF6))
            Spacer(modifier = Modifier.height(4.dp))
            Icon(Icons.Default.NearMe, "导航", tint = Color(0xFF2D7CF6), modifier = Modifier.size(20.dp))
        }
    }
    Divider(modifier = Modifier.padding(start = 76.dp))
}
