package com.phoneuse.mdidi.ui.screens

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import com.phoneuse.mdidi.data.AppDatabase
import com.phoneuse.mdidi.data.SeedLoader
import com.phoneuse.mdidi.data.WorldBus
import com.phoneuse.mdidi.ui.theme.AppColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LocationSearchScreen(navController: NavController, mode: String) {
    val context = LocalContext.current
    val worldVersion by WorldBus.version.collectAsState()
    val allLocations = remember { SeedLoader.getLocations(context) }
    val db = remember { AppDatabase(context) }
    remember { db.initSeedAddresses(SeedLoader.getSavedAddresses(context)); true }
    val savedAddresses = remember { db.getUserAddresses() }
    val favorites = remember { db.getFavorites() }
    val recommendedCity = remember(savedAddresses, allLocations) {
        val home = savedAddresses.find { it.tag == "家" || it.isDefault }
        allLocations.find { it.name == home?.name || it.address == home?.address }
            ?.city ?: "北京市"
    }

    var query by remember { mutableStateOf("") }
    var selectedTab by remember { mutableStateOf(0) }
    val tabs = listOf("家", "公司", "收藏夹", "地图选点")

    val searchResults = remember(query, worldVersion) {
        if (query.isBlank()) emptyList()
        else SeedLoader.searchLocations(context, query)
    }

    val isFrom = mode.endsWith("from")
    fun chooseLocation(location: com.phoneuse.mdidi.data.Location) {
        if (mode.startsWith("booking_")) {
            navController.previousBackStackEntry?.savedStateHandle?.set(if (isFrom) "from_id" else "to_id", location.id)
            navController.popBackStack()
        } else if (isFrom) {
            navController.previousBackStackEntry?.savedStateHandle?.apply {
                set("from_id", location.id); set("from_source", "manual")
                set("from_name", location.name); set("from_address", location.address)
            }
            navController.popBackStack()
        } else navController.navigate("vehicle_selection/${location.id}")
    }
    val title = if (isFrom) "请输入起点" else "请输入市内/跨城目的地"
    val focusRequester = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
    }

    Column(modifier = Modifier.fillMaxSize().background(Color.White)) {
        // Top bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = { navController.popBackStack() }) {
                Icon(Icons.Filled.ArrowBack, contentDescription = "返回")
            }

            // Search input
            Row(
                modifier = Modifier
                    .weight(1f)
                    .height(40.dp)
                    .clip(RoundedCornerShape(20.dp))
                    .background(AppColors.SearchBarBg)
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(if (isFrom) AppColors.Green else AppColors.Primary)
                )
                Spacer(modifier = Modifier.width(8.dp))
                BasicTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    modifier = Modifier.weight(1f).focusRequester(focusRequester),
                    decorationBox = { inner ->
                        if (query.isEmpty()) {
                            Text(title, fontSize = 14.sp, color = AppColors.TextSecondary)
                        }
                        inner()
                    }
                )
                if (query.isNotEmpty()) {
                    Icon(
                        Icons.Filled.Close, contentDescription = "清除",
                        modifier = Modifier.size(18.dp).clickable { query = "" },
                        tint = AppColors.TextSecondary
                    )
                }
            }

            if (query.isNotEmpty()) {
                TextButton(onClick = { query = "" }) {
                    Text("取消", color = AppColors.TextPrimary)
                }
            }
        }

        // Tabs
        if (query.isEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                tabs.forEachIndexed { index, tab ->
                    val icon = when (index) {
                        0 -> Icons.Filled.Home
                        1 -> Icons.Filled.Business
                        2 -> Icons.Filled.Star
                        else -> Icons.Filled.LocationOn
                    }
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (selectedTab == index) AppColors.Surface else Color.Transparent)
                            .clickable { selectedTab = index }
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(icon, contentDescription = null,
                            modifier = Modifier.size(16.dp), tint = AppColors.TextPrimary)
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(tab, fontSize = 13.sp, color = AppColors.TextPrimary)
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))
            Divider(color = AppColors.Divider)
        }

        // Content
        LazyColumn(modifier = Modifier.fillMaxSize()) {
            if (query.isNotEmpty()) {
                // Search results
                if (searchResults.isEmpty()) {
                    item {
                        Box(modifier = Modifier.fillMaxWidth().padding(32.dp),
                            contentAlignment = Alignment.Center) {
                            Text("未找到匹配的地点", color = AppColors.TextSecondary)
                        }
                    }
                } else {
                    items(searchResults) { location ->
                        LocationItem(
                            name = location.name,
                            address = location.address,
                            distance = location.distance,
                            onClick = {
                                chooseLocation(location)
                            }
                        )
                    }
                }
            } else {
                when (selectedTab) {
                    0 -> {
                        // Home address
                        val homeAddr = savedAddresses.find { it.tag == "家" }
                        val homeLocation = allLocations.find {
                            it.name == homeAddr?.name || it.address == homeAddr?.address
                        }
                        if (homeAddr != null) {
                            item {
                                LocationItem(
                                    name = homeAddr.name,
                                    address = homeAddr.address,
                                    distance = "",
                                    onClick = {
                                        homeLocation?.let(::chooseLocation)
                                    }
                                )
                            }
                        } else {
                            item {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { navController.navigate("address_setting/家") }
                                        .padding(16.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(Icons.Filled.Add, contentDescription = null, tint = AppColors.Primary)
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text("设置家庭地址", color = AppColors.Primary)
                                }
                            }
                        }
                    }
                    1 -> {
                        val companyAddr = savedAddresses.find { it.tag == "公司" }
                        val companyLocation = allLocations.find {
                            it.name == companyAddr?.name || it.address == companyAddr?.address
                        }
                        if (companyAddr != null) {
                            item {
                                LocationItem(
                                    name = companyAddr.name,
                                    address = companyAddr.address,
                                    distance = "",
                                    onClick = {
                                        companyLocation?.let(::chooseLocation)
                                    }
                                )
                            }
                        } else {
                            item {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { navController.navigate("address_setting/公司") }
                                        .padding(16.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(Icons.Filled.Add, contentDescription = null, tint = AppColors.Primary)
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text("设置公司地址", color = AppColors.Primary)
                                }
                            }
                        }
                    }
                    2 -> {
                        // Favorites
                        if (favorites.isEmpty()) {
                            item {
                                Box(modifier = Modifier.fillMaxWidth().padding(32.dp),
                                    contentAlignment = Alignment.Center) {
                                    Text("暂无收藏地点", color = AppColors.TextSecondary)
                                }
                            }
                        } else {
                            items(favorites) { fav ->
                                LocationItem(
                                    name = fav.locationName,
                                    address = fav.locationAddress,
                                    distance = "",
                                    onClick = {
                                        val loc = SeedLoader.getLocation(context, fav.locationId)
                                        loc?.let(::chooseLocation)
                                    }
                                )
                            }
                        }
                    }
                    3 -> {
                        item {
                            Box(modifier = Modifier.fillMaxWidth().padding(32.dp),
                                contentAlignment = Alignment.Center) {
                                Text("地图选点暂不可用，请搜索或选择地点", color = AppColors.TextSecondary, fontSize = 15.sp)
                            }
                        }
                    }
                }

                // Recent/recommended locations
                if (selectedTab != 2 && selectedTab != 3) {
                    item {
                        Spacer(modifier = Modifier.height(8.dp))
                        Text("为你推荐", fontSize = 13.sp, color = AppColors.Primary,
                            modifier = Modifier.padding(horizontal = 16.dp))
                        Spacer(modifier = Modifier.height(4.dp))
                    }
                    val nearby = allLocations.filter { it.city == recommendedCity }.take(10)
                    items(nearby) { location ->
                        LocationItem(
                            name = location.name,
                            address = location.address,
                            distance = location.distance,
                            onClick = {
                                chooseLocation(location)
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LocationItem(name: String, address: String, distance: String, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.LocationOn, contentDescription = null,
                modifier = Modifier.size(18.dp), tint = AppColors.TextSecondary)
            Spacer(modifier = Modifier.width(8.dp))
            Text(name, fontSize = 15.sp, color = AppColors.TextPrimary,
                fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
            if (distance.isNotEmpty()) {
                Text(distance, fontSize = 13.sp, color = AppColors.Primary)
            }
        }
        if (address.isNotEmpty()) {
            Text(address, fontSize = 12.sp, color = AppColors.TextSecondary,
                modifier = Modifier.padding(start = 26.dp, top = 2.dp))
        }
        Spacer(modifier = Modifier.height(4.dp))
        Divider(color = AppColors.Divider, modifier = Modifier.padding(start = 26.dp))
    }
}
