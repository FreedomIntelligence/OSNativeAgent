package com.phoneuse.mdidi.ui.screens

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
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
import com.phoneuse.mdidi.data.AppDatabase
import com.phoneuse.mdidi.data.SeedLoader
import com.phoneuse.mdidi.ui.theme.AppColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddressSettingScreen(navController: NavController, addressType: String) {
    val context = LocalContext.current
    val db = remember { AppDatabase(context) }
    val allLocations = remember { SeedLoader.getLocations(context).filter { it.city == "北京市" } }

    var searchQuery by remember { mutableStateOf("") }
    val searchResults = remember(searchQuery) {
        if (searchQuery.isBlank()) allLocations.take(10)
        else SeedLoader.searchLocations(context, searchQuery)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("设置${addressType}地址") },
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.White)
            )
        }
    ) { padding ->
        Column(modifier = Modifier.padding(padding).fillMaxSize()) {
            // Search input
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(AppColors.SearchBarBg)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Filled.Search, contentDescription = null,
                    tint = AppColors.TextSecondary, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                BasicTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                    decorationBox = { inner ->
                        if (searchQuery.isEmpty()) {
                            Text("设置${addressType}地址", fontSize = 14.sp, color = AppColors.Primary)
                        }
                        inner()
                    }
                )
            }

            // Quick actions
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(AppColors.Surface)
                        .clickable {
                            // Use first Beijing location as "current location"
                            val loc = allLocations.firstOrNull()
                            if (loc != null) {
                                db.addAddress(addressType, loc.name, loc.address, true)
                                navController.popBackStack()
                            }
                        }
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Filled.MyLocation, contentDescription = null,
                        tint = AppColors.Primary, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("我的位置", fontSize = 13.sp)
                }
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(AppColors.Surface)
                        .clickable {
                            val loc = allLocations.firstOrNull()
                            if (loc != null) {
                                db.addAddress(addressType, loc.name, loc.address, true)
                                navController.popBackStack()
                            }
                        }
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Filled.LocationOn, contentDescription = null,
                        tint = AppColors.Primary, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("地图选点", fontSize = 13.sp)
                }
            }

            Spacer(modifier = Modifier.height(8.dp))
            Divider(color = AppColors.Divider)

            // Location list
            LazyColumn {
                items(searchResults) { location ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                db.addAddress(addressType, location.name, location.address, true)
                                navController.popBackStack()
                            }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Filled.LocationOn, contentDescription = null,
                            tint = AppColors.TextSecondary, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(location.name, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                            Text(location.address, fontSize = 12.sp, color = AppColors.TextSecondary)
                        }
                        if (location.distance.isNotEmpty()) {
                            Text(location.distance, fontSize = 12.sp, color = AppColors.TextSecondary)
                        }
                    }
                    Divider(color = AppColors.Divider, modifier = Modifier.padding(start = 46.dp))
                }
            }
        }
    }
}
