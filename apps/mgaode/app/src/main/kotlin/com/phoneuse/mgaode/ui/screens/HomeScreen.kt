package com.phoneuse.mgaode.ui.screens

import android.widget.Toast
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import com.phoneuse.mgaode.ui.components.FakeMapView

private data class ServiceItem(val name: String, val icon: ImageVector, val route: String, val color: Color)

private val services = listOf(
    ServiceItem("驾车", Icons.Default.DirectionsCar, "route_plan?start=&end=", Color(0xFF2D7CF6)),
    ServiceItem("公交地铁", Icons.Default.DirectionsBus, "route_plan?start=&end=&mode=公共交通", Color(0xFF00B67A)),
    ServiceItem("打车", Icons.Default.LocalTaxi, "taxi", Color(0xFF2D7CF6)),
    ServiceItem("实时公交", Icons.Default.DepartureBoard, "nearby/公交站", Color(0xFF00B67A)),
    ServiceItem("订酒店", Icons.Default.Hotel, "hotel_list", Color(0xFF9C27B0)),
    ServiceItem("火车票机票", Icons.Default.Flight, "nearby/交通", Color(0xFF2D7CF6)),
    ServiceItem("顺风车", Icons.Default.CarRental, "taxi", Color(0xFF00B67A)),
    ServiceItem("周边游", Icons.Default.TravelExplore, "explore", Color(0xFF4CAF50)),
    ServiceItem("加油站", Icons.Default.LocalGasStation, "nearby/加油站", Color(0xFFFF6633)),
    ServiceItem("更多工具", Icons.Default.MoreHoriz, "explore", Color(0xFF607D8B))
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(navController: NavController) {
    val context = LocalContext.current
    var locationRequest by remember { mutableStateOf(0) }
    val location = key(locationRequest) {
        com.phoneuse.mgaode.ui.location.rememberMapLocation(requestPermission = locationRequest > 0)
    }
    var showMoreMenu by remember { mutableStateOf(false) }
    var showLayerPanel by remember { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxSize()) {
        // Map area with fake roads
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        ) {
            FakeMapView(
                modifier = Modifier.fillMaxSize(),
                showLocationDot = true
            )

            if (locationRequest > 0) {
                Text(
                    if (location.origin == com.phoneuse.mgaode.data.LocationOrigin.FRAMEWORK)
                        "当前位置 ${location.point.latitude}, ${location.point.longitude} · 精度约${location.accuracyMeters?.toInt() ?: 0}米"
                    else "暂时无法获取当前位置，请检查定位权限与系统定位后重试",
                    modifier = Modifier.align(Alignment.BottomStart).background(Color.White).padding(12.dp),
                    color = Color(0xFF333333), fontSize = 12.sp,
                )
            }
            // Map overlay controls
            Column(modifier = Modifier.fillMaxSize()) {
                Spacer(modifier = Modifier.height(40.dp))

                Box(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(end = 12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        // "+" button with dropdown menu
                        Box {
                            SmallFloatingActionButton(
                                onClick = { showMoreMenu = true },
                                containerColor = Color.White
                            ) {
                                Icon(Icons.Default.Add, "更多", tint = Color(0xFF2D7CF6))
                            }
                            DropdownMenu(
                                expanded = showMoreMenu,
                                onDismissRequest = { showMoreMenu = false }
                            ) {
                                DropdownMenuItem(
                                    text = { Text("扫一扫") },
                                    onClick = {
                                        showMoreMenu = false
                                        Toast.makeText(context, "扫一扫功能", Toast.LENGTH_SHORT).show()
                                    },
                                    leadingIcon = { Icon(Icons.Default.QrCodeScanner, null, tint = Color(0xFF333333)) }
                                )
                                DropdownMenuItem(
                                    text = { Text("通知") },
                                    onClick = {
                                        showMoreMenu = false
                                        navController.navigate("messages")
                                    },
                                    leadingIcon = { Icon(Icons.Default.Notifications, null, tint = Color(0xFF333333)) }
                                )
                                DropdownMenuItem(
                                    text = { Text("反馈") },
                                    onClick = {
                                        showMoreMenu = false
                                        Toast.makeText(context, "感谢您的反馈", Toast.LENGTH_SHORT).show()
                                    },
                                    leadingIcon = { Icon(Icons.Default.Feedback, null, tint = Color(0xFF333333)) }
                                )
                            }
                        }

                        // 图层 button
                        SmallFloatingActionButton(
                            onClick = { Toast.makeText(context, "地图服务暂不可用", Toast.LENGTH_SHORT).show() },
                            containerColor = Color.White
                        ) {
                            Icon(Icons.Default.Layers, "图层", tint = Color(0xFF2D7CF6))
                        }
                    }
                }

                Spacer(modifier = Modifier.weight(1f))

                Box(modifier = Modifier.fillMaxWidth().padding(end = 12.dp, bottom = 8.dp)) {
                    Column(
                        modifier = Modifier.align(Alignment.BottomEnd),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        SmallFloatingActionButton(
                            onClick = { locationRequest += 1 },
                            containerColor = Color.White
                        ) {
                            Icon(Icons.Default.MyLocation, "定位", tint = Color(0xFF2D7CF6))
                        }
                        FloatingActionButton(
                            onClick = { navController.navigate("route_plan?start=&end=") },
                            containerColor = Color(0xFF2D7CF6),
                            modifier = Modifier.size(48.dp)
                        ) {
                            Icon(Icons.Default.NearMe, "路线", tint = Color.White)
                        }
                    }
                }
            }
        }

        // Bottom panel
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color.White)
                .padding(horizontal = 16.dp)
        ) {
            // Search bar
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 12.dp)
                    .clickable { navController.navigate("search") },
                shape = RoundedCornerShape(24.dp),
                color = Color(0xFFF5F5F5)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Default.Search, "搜索", tint = Color(0xFF999999))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("查找地点、公交、地铁", color = Color(0xFF999999), fontSize = 15.sp)
                }
            }

            // Service icon grid
            LazyVerticalGrid(
                columns = GridCells.Fixed(5),
                modifier = Modifier.height(200.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                items(services) { svc ->
                    Column(
                        modifier = Modifier
                            .clickable {
                                navController.navigate(svc.route)
                            }
                            .padding(4.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = svc.color.copy(alpha = 0.1f),
                            modifier = Modifier.size(44.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(svc.icon, svc.name, tint = svc.color, modifier = Modifier.size(24.dp))
                            }
                        }
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(svc.name, fontSize = 11.sp, color = Color(0xFF333333), maxLines = 1)
                    }
                }
            }

            // Quick links
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                listOf("设置家" to Icons.Default.Home, "设置单位" to Icons.Default.Business, "常去地点" to Icons.Default.AddLocation).forEach { (label, icon) ->
                    OutlinedButton(
                        onClick = {
                            Toast.makeText(context, "地址管理暂不可用，尚未保存", Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(20.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Icon(icon, label, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(label, fontSize = 12.sp, maxLines = 1)
                    }
                }
            }
        }
    }

    // Map Layer Panel (BottomSheet dialog)
    if (showLayerPanel) {
        MapLayerPanel(onDismiss = { showLayerPanel = false })
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MapLayerPanel(onDismiss: () -> Unit) {
    val context = LocalContext.current
    var selectedMapType by remember { mutableStateOf(0) }
    var selectedAppearance by remember { mutableStateOf(0) }

    val mapTypes = listOf("标准地图", "卫星地图", "公共交通")
    val mapTypeIcons = listOf(Icons.Default.Map, Icons.Default.Satellite, Icons.Default.DirectionsBus)
    val appearances = listOf("经典模式", "深色模式", "跟随系统")
    val overlays = listOf(
        "路况" to Icons.Default.Traffic,
        "交通事件" to Icons.Default.Warning,
        "我的收藏" to Icons.Default.Star,
        "AR打卡" to Icons.Default.CameraAlt,
        "热点区域" to Icons.Default.TrendingUp
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("图层", fontWeight = FontWeight.Bold, fontSize = 18.sp)
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Default.Close, "关闭")
                }
            }
        },
        text = {
            Column {
                // Map type selection
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    mapTypes.forEachIndexed { idx, name ->
                        val isSelected = idx == selectedMapType
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = if (isSelected) Color(0xFF2D7CF6).copy(alpha = 0.1f) else Color(0xFFF5F5F5),
                            border = if (isSelected) BorderStroke(2.dp, Color(0xFF2D7CF6)) else null,
                            modifier = Modifier
                                .weight(1f)
                                .height(72.dp)
                                .clickable {
                                    selectedMapType = idx
                                    Toast.makeText(context, "地图服务暂不可用", Toast.LENGTH_SHORT).show()
                                }
                        ) {
                            Column(
                                modifier = Modifier.fillMaxSize().padding(8.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center
                            ) {
                                Icon(
                                    mapTypeIcons[idx],
                                    null,
                                    tint = if (isSelected) Color(0xFF2D7CF6) else Color(0xFF666666),
                                    modifier = Modifier.size(28.dp)
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    name,
                                    fontSize = 11.sp,
                                    color = if (isSelected) Color(0xFF2D7CF6) else Color(0xFF666666)
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))

                // Appearance
                Text("外观设置", fontSize = 13.sp, color = Color(0xFF999999))
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    appearances.forEachIndexed { idx, name ->
                        val isSelected = idx == selectedAppearance
                        Surface(
                            shape = RoundedCornerShape(20.dp),
                            color = if (isSelected) Color(0xFF2D7CF6) else Color(0xFFF5F5F5),
                            modifier = Modifier
                                .clickable {
                                    selectedAppearance = idx
                                    Toast.makeText(context, "地图服务暂不可用", Toast.LENGTH_SHORT).show()
                                }
                        ) {
                            Text(
                                name,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                                fontSize = 13.sp,
                                color = if (isSelected) Color.White else Color(0xFF666666)
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))

                // Map display overlays
                Text("地图显示", fontSize = 13.sp, color = Color(0xFF999999))
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly
                ) {
                    overlays.forEach { (name, icon) ->
                        Column(
                            modifier = Modifier
                                .clickable {
                                    Toast.makeText(context, name, Toast.LENGTH_SHORT).show()
                                }
                                .padding(4.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Surface(
                                shape = RoundedCornerShape(50),
                                color = Color(0xFF2D7CF6).copy(alpha = 0.1f),
                                modifier = Modifier.size(40.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(icon, name, tint = Color(0xFF2D7CF6), modifier = Modifier.size(20.dp))
                                }
                            }
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(name, fontSize = 10.sp, color = Color(0xFF666666), maxLines = 1)
                        }
                    }
                }
            }
        },
        confirmButton = {}
    )
}
