package com.phoneuse.mgaode.ui.screens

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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import com.phoneuse.mgaode.data.MapQueryPolicy
import com.phoneuse.mgaode.data.SeedLoader
import com.phoneuse.mgaode.data.WorldBus
import com.phoneuse.mgaode.ui.location.rememberMapLocation
import com.phoneuse.mgaode.ui.location.sourceLabel

private val CATEGORY_MAPPING = mapOf(
    "美食" to "餐饮",
    "停车场" to "交通",
    "超市" to "购物",
    "公交站" to "交通"
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NearbyScreen(navController: NavController, category: String) {
    val context = LocalContext.current
    val mappedCategory = CATEGORY_MAPPING[category] ?: category
    // DMW C1: re-read the baseline from sqlite when RESET bumps WorldBus.
    val worldVersion by WorldBus.version.collectAsState()
    val location = rememberMapLocation()
    val candidates = remember(worldVersion) {
        val direct = SeedLoader.getPOIsByCategory(context, mappedCategory)
        if (direct.isNotEmpty()) direct
        else SeedLoader.getPOIs(context).filter {
            it.subCategory.contains(category) || it.tags.any { t -> t.contains(category) }
        }
    }
    val places = remember(candidates, location.point) {
        MapQueryPolicy.nearby(
            pois = candidates,
            origin = location.point,
            limit = candidates.size.coerceIn(1, 100),
        )
    }

    Column(modifier = Modifier.fillMaxSize().background(Color.White)) {
        TopAppBar(
            title = { Text("附近$category") },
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

        if (places.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.Default.LocationOff, null, modifier = Modifier.size(48.dp), tint = Color(0xFFCCCCCC))
                    Spacer(modifier = Modifier.height(8.dp))
                    Text("附近暂无${category}", color = Color(0xFF999999))
                }
            }
        } else {
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                Text("按实际距离排序 · 共${places.size}个结果", fontSize = 13.sp, color = Color(0xFF777777))
                Text(location.sourceLabel(), fontSize = 12.sp, color = Color(0xFF999999))
            }
            LazyColumn {
                items(places, key = { it.poi.id }) { place ->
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
