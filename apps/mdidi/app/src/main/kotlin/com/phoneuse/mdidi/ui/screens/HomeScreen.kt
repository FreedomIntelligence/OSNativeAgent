package com.phoneuse.mdidi.ui.screens

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import com.phoneuse.mdidi.location.PickupLocationSource
import com.phoneuse.mdidi.data.RideLocationResolver
import com.phoneuse.mdidi.data.AppDatabase
import com.phoneuse.mdidi.data.SeedLoader
import com.phoneuse.mdidi.ui.components.FakeMapView
import com.phoneuse.mdidi.ui.theme.AppColors

@Composable
fun HomeScreen(navController: NavController) {
    val context = LocalContext.current
    val services = remember { SeedLoader.getServices(context) }
    val locations = remember { SeedLoader.getLocations(context) }
    val db = remember { AppDatabase(context) }
    // Import seed addresses to DB on first run
    remember { db.initSeedAddresses(SeedLoader.getSavedAddresses(context)); true }
    val savedAddresses = remember { db.getUserAddresses() }
    val coupons = remember { SeedLoader.getCoupons(context).filter { !it.isUsed } }
    val defaultCity = remember(savedAddresses, locations) {
        val home = savedAddresses.find { it.tag == "家" || it.isDefault }
        locations.find { it.name == home?.name || it.address == home?.address }
            ?.city?.removeSuffix("市") ?: "北京"
    }

    val selectedCity by navController.currentBackStackEntry
        ?.savedStateHandle?.getStateFlow("selected_city", defaultCity)
        ?.collectAsState() ?: remember { mutableStateOf(defaultCity) }

    // Listen for pickup location changes from LocationSearchScreen
    val selectedFromName by navController.currentBackStackEntry
        ?.savedStateHandle?.getStateFlow<String?>("from_name", null)
        ?.collectAsState() ?: remember { mutableStateOf(null) }

    val pickupState = remember { navController.currentBackStackEntry?.savedStateHandle }
    val pickupSource by pickupState?.getStateFlow("from_source", "")?.collectAsState()
        ?: remember { mutableStateOf("") }
    val locationSource = remember { PickupLocationSource(context) }
    var locating by remember { mutableStateOf(false) }
    var locationStatus by remember { mutableStateOf<String?>(null) }
    var cancelLocation by remember { mutableStateOf<(() -> Unit)?>(null) }
    fun locate() {
        cancelLocation?.invoke()
        if (pickupState?.get<String>("from_source") == "device_location") {
            pickupState.set<String?>("from_name", null)
            pickupState.set<String?>("from_address", null)
            pickupState.set("from_source", "")
            pickupState.remove<Double>("from_lat")
            pickupState.remove<Double>("from_lng")
        }
        locating = true
        locationStatus = "正在获取当前位置…"
        cancelLocation = locationSource.request { fix, error ->
            locating = false
            if (fix != null) {
                val place = RideLocationResolver.resolve(fix.point, locations)
                pickupState?.apply {
                    set("from_name", if (place.canonicalLocationId != null) "${place.name}附近" else "当前位置")
                    set("from_address", "${place.address}（定位点，请确认）")
                    set("from_lat", fix.point.latitude)
                    set("from_lng", fix.point.longitude)
                    set("from_source", "device_location")
                    place.canonicalLocationId?.let { id ->
                        locations.find { it.id == id }?.city?.removeSuffix("市")?.let { set("selected_city", it) }
                    }
                }
                locationStatus = "当前位置 · 精度约${fix.accuracyMeters.toInt()}米，请确认上车点"
            } else {
                locationStatus = error
            }
        }
    }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (locationSource.hasPermission()) locate()
        else locationStatus = "未授予定位权限，请手动选择上车点"
    }
    LaunchedEffect(Unit) {
        if ((selectedFromName == null || pickupSource == "device_location") && locationSource.hasPermission()) locate()
    }
    DisposableEffect(Unit) { onDispose { cancelLocation?.invoke() } }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.White)
    ) {
        // Map area with fake map
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(260.dp)
        ) {
            FakeMapView(
                modifier = Modifier.fillMaxSize(),
                showLocationDot = false
            )

            // Top bar overlay
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "$selectedCity",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    color = AppColors.TextPrimary,
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .background(Color.White.copy(alpha = 0.9f))
                        .clickable { navController.navigate("city_selector") }
                        .padding(horizontal = 8.dp, vertical = 4.dp)
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("乘车码", fontSize = 13.sp, color = AppColors.TextPrimary,
                        modifier = Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .background(Color.White.copy(alpha = 0.9f))
                            .clickable { navController.navigate("service_placeholder/乘车码") }
                            .padding(horizontal = 8.dp, vertical = 4.dp))
                    Text("扫一扫", fontSize = 13.sp, color = AppColors.TextPrimary,
                        modifier = Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .background(Color.White.copy(alpha = 0.9f))
                            .clickable { navController.navigate("service_placeholder/扫一扫") }
                            .padding(horizontal = 8.dp, vertical = 4.dp))
                }
            }

            // Relocate button
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(16.dp)
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(Color.White)
                    .clickable(enabled = !locating) {
                        if (locationSource.hasPermission()) locate()
                        else permissionLauncher.launch(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION))
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Filled.MyLocation, contentDescription = "定位",
                    modifier = Modifier.size(20.dp), tint = AppColors.TextPrimary)
            }
        }

        // Bottom panel
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
        ) {
            Spacer(modifier = Modifier.height(12.dp))

            // Coupon banner
            if (coupons.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(AppColors.TagBg)
                        .clickable { navController.navigate("coupons") }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("打车${coupons.first().amount.toInt()}元起", fontSize = 13.sp,
                        color = AppColors.Primary, fontWeight = FontWeight.Bold)
                    Spacer(modifier = Modifier.weight(1f))
                    Text("查看", fontSize = 13.sp, color = AppColors.Primary,
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .background(AppColors.Primary)
                            .padding(horizontal = 12.dp, vertical = 4.dp),
                        fontWeight = FontWeight.Medium
                    )
                }
                Spacer(modifier = Modifier.height(12.dp))
            }

            // A saved home is an address shortcut, not evidence of the device location.
            val displayFromName = selectedFromName ?: "请选择上车点"
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(AppColors.Green)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text("从 ", fontSize = 14.sp, color = AppColors.TextSecondary)
                Text(
                    displayFromName,
                    fontSize = 14.sp, color = AppColors.Primary,
                    modifier = Modifier.clickable { navController.navigate("location_search/from") }
                )
                Text(" 上车", fontSize = 14.sp, color = AppColors.TextSecondary)
            }

            (if (pickupSource == "manual") "已手动选择上车点" else locationStatus)?.let {
                Text(it, fontSize = 12.sp, color = AppColors.TextSecondary,
                    modifier = Modifier.padding(top = 8.dp))
            }

            Spacer(modifier = Modifier.height(12.dp))

            // Destination search bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .clip(RoundedCornerShape(24.dp))
                    .border(1.dp, AppColors.Divider, RoundedCornerShape(24.dp))
                    .clickable { navController.navigate("location_search/to") }
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Filled.Search, contentDescription = null,
                    tint = AppColors.TextSecondary, modifier = Modifier.size(20.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text("您想去哪里？", fontSize = 16.sp, color = AppColors.TextSecondary,
                    fontWeight = FontWeight.Medium)
            }

            Spacer(modifier = Modifier.height(8.dp))

            // Quick action buttons
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                listOf("AI叫车" to "ai", "预约" to "booking", "帮人叫车" to "help_call", "接送机" to "airport").forEach { (label, route) ->
                    Text(
                        text = label,
                        fontSize = 13.sp,
                        color = if (label == "AI叫车") AppColors.Primary else AppColors.TextSecondary,
                        modifier = Modifier.clickable {
                            when (route) {
                                "booking" -> navController.navigate("booking")
                                "airport" -> navController.navigate("booking?tab=1")
                                "help_call" -> navController.navigate("help_call")
                                else -> navController.navigate("location_search/to")
                            }
                        }
                    )
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // Service grid (3x5 = 15 services)
            val gridServices = services.take(15)
            Column {
                for (row in gridServices.chunked(5)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly
                    ) {
                        row.forEach { service ->
                            Column(
                                modifier = Modifier
                                    .width(64.dp)
                                    .clickable {
                                        when (service.route) {
                                            "ride" -> navController.navigate("location_search/to")
                                            "bus_routes" -> navController.navigate("bus_routes")
                                            "booking" -> navController.navigate("booking")
                                            else -> navController.navigate("service_placeholder/${service.name}")
                                        }
                                    }
                                    .padding(vertical = 8.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                val emoji = when (service.icon) {
                                    "taxi" -> "\uD83D\uDE95"
                                    "carpool" -> "\uD83D\uDE99"
                                    "designated" -> "\uD83E\uDDD1\u200D\u2708\uFE0F"
                                    "bus" -> "\uD83D\uDE8C"
                                    "bike" -> "\uD83D\uDEB2"
                                    "bargain" -> "\uD83C\uDF1F"
                                    "errand" -> "\uD83D\uDCE6"
                                    "loan" -> "\uD83D\uDCB0"
                                    "fuel" -> "\u26FD"
                                    "metro" -> "\uD83D\uDE87"
                                    "carwash" -> "\uD83D\uDEBF"
                                    "premium" -> "\uD83D\uDE98"
                                    "rental" -> "\uD83D\uDD11"
                                    "tickets" -> "\u2708\uFE0F"
                                    "more" -> "\u2699\uFE0F"
                                    else -> "\uD83D\uDE97"
                                }
                                Text(emoji, fontSize = 28.sp)
                                Text(service.name, fontSize = 11.sp,
                                    color = AppColors.TextPrimary, maxLines = 1)
                            }
                        }
                        // Pad empty cells
                        repeat(5 - row.size) {
                            Spacer(modifier = Modifier.width(64.dp))
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // Bottom services
            Divider(color = AppColors.Divider)
            Spacer(modifier = Modifier.height(8.dp))
            Text("一个滴滴，畅行全城", fontSize = 14.sp, color = AppColors.TextPrimary,
                fontWeight = FontWeight.Medium)
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                listOf("火车票", "包车", "电单车", "搬家").forEach { label ->
                    Text(
                        text = label,
                        fontSize = 13.sp,
                        color = AppColors.Primary,
                        modifier = Modifier
                            .clip(RoundedCornerShape(16.dp))
                            .background(AppColors.TagBg)
                            .clickable { navController.navigate("service_placeholder/$label") }
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.height(80.dp))
        }
    }
}
