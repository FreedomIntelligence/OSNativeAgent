package com.phoneuse.mdidi.ui.screens

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import com.phoneuse.mdidi.data.AppDatabase
import com.phoneuse.mdidi.data.RidePoint
import com.phoneuse.mdidi.data.SeedLoader
import com.phoneuse.mdidi.domain.RideSkillDomainService
import com.phoneuse.mdidi.ui.components.FakeMapView
import com.phoneuse.mdidi.ui.theme.AppColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun VehicleSelectionScreen(navController: NavController, toLocationId: Int, fromLocationId: Int? = null,
    booking: com.phoneuse.mdidi.data.RideBooking = com.phoneuse.mdidi.data.RideBooking()) {
    val context = LocalContext.current
    val vehicleTypes = remember { SeedLoader.getVehicleTypes(context) }
    val locations = remember { SeedLoader.getLocations(context) }
    val toLocation = remember(toLocationId, locations) { locations.find { it.id == toLocationId } }
    val db = remember { AppDatabase(context) }
    val rideDomain = remember { RideSkillDomainService(context) }
    val scope = rememberCoroutineScope()
    remember { db.initSeedAddresses(SeedLoader.getSavedAddresses(context)); true }
    val savedAddresses = remember { db.getUserAddresses() }

    // Read user-selected pickup from home screen's savedStateHandle
    val homeFromName = try {
        navController.getBackStackEntry("home").savedStateHandle.get<String>("from_name")
    } catch (_: Exception) { null }
    val homeFromAddress = try {
        navController.getBackStackEntry("home").savedStateHandle.get<String>("from_address")
    } catch (_: Exception) { null }

    val pickupState = runCatching { navController.getBackStackEntry("home").savedStateHandle }.getOrNull()
    val devicePoint = if (pickupState?.get<String>("from_source") == "device_location") {
        val latitude = pickupState.get<Double>("from_lat")
        val longitude = pickupState.get<Double>("from_lng")
        if (latitude != null && longitude != null) RidePoint(latitude, longitude) else null
    } else null
    val explicitFrom = locations.find { it.id == fromLocationId }
    val fromName = explicitFrom?.name ?: homeFromName ?: "请选择上车点"
    val fromAddress = explicitFrom?.address ?: homeFromAddress ?: ""
    val toName = toLocation?.name ?: "未知目的地"
    val toAddress = toLocation?.address ?: ""

    // Deterministic product quote shared with the DiDi-compatible AppFunctions.
    val fromLocation = remember(fromName, fromAddress, locations) {
        locations.find { it.name == fromName }
            ?: locations.find { it.address == fromAddress }
    }
    val fromPoint = (if (fromLocationId == null) devicePoint else null) ?: fromLocation?.let { location ->
        val latitude = location.latitude
        val longitude = location.longitude
        if (latitude != null && longitude != null) RidePoint(latitude, longitude) else null
    }
    val toPoint = toLocation?.let { location ->
        val latitude = location.latitude
        val longitude = location.longitude
        if (latitude != null && longitude != null) RidePoint(latitude, longitude) else null
    }
    val preparedQuote = remember(fromName, fromAddress, toName, toAddress, fromPoint, toPoint) {
        if (fromPoint == null || toPoint == null) null else rideDomain.prepareQuote(
            fromName = fromName,
            fromAddress = fromAddress,
            from = fromPoint,
            toName = toName,
            toAddress = toAddress,
            to = toPoint,
        )
    }
    val distKm = preparedQuote?.route?.distanceKm ?: 0.0
    val durationMin = preparedQuote?.route?.durationMinutes ?: 0

    var selectedVehicleIds by remember { mutableStateOf(setOf(1)) }
    var selectedCategoryTab by remember { mutableStateOf(0) }
    val categories = listOf("推荐", "拼车", "特价", "快速", "舒适", "六座", "更多")

    val filteredVehicles = remember(selectedCategoryTab) {
        if (selectedCategoryTab == 0) vehicleTypes
        else vehicleTypes.filter { it.category == categories[selectedCategoryTab] }
    }

    var showOrderDialog by remember { mutableStateOf(false) }
    var submitting by remember { mutableStateOf(false) }
    val requestId = androidx.compose.runtime.saveable.rememberSaveable { java.util.UUID.randomUUID().toString() }
    var orderError by remember { mutableStateOf<String?>(null) }

    Column(modifier = Modifier.fillMaxSize().background(Color.White)) {
        // Map area with route
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(220.dp)
        ) {
            FakeMapView(
                modifier = Modifier.fillMaxSize(),
                showRoute = preparedQuote != null,
                startLabel = fromName,
                endLabel = toName,
                routeSeed = (fromName + toName).hashCode(),
                showLocationDot = false
            )

            IconButton(
                onClick = { navController.popBackStack() },
                modifier = Modifier.align(Alignment.TopStart).padding(4.dp)
            ) {
                Icon(Icons.Filled.ArrowBack, contentDescription = "返回",
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(Color.White)
                        .padding(6.dp))
            }

            // Route info overlay
            Row(
                modifier = Modifier.align(Alignment.BottomStart).padding(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(if (preparedQuote == null) "请先选择有效的上车点和目的地" else "全程 ${String.format("%.1f", distKm)}km", fontSize = 12.sp,
                    color = AppColors.Green, fontWeight = FontWeight.Medium,
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .background(Color.White)
                        .padding(horizontal = 6.dp, vertical = 2.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text("约${durationMin}分钟", fontSize = 12.sp,
                    color = AppColors.TextSecondary,
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .background(Color.White)
                        .padding(horizontal = 6.dp, vertical = 2.dp))
            }

            // Waypoint button
            Column(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(Icons.Filled.MyLocation, contentDescription = null,
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(Color.White)
                        .padding(6.dp),
                    tint = AppColors.TextPrimary)
                Spacer(modifier = Modifier.height(8.dp))
                Text("途经点", fontSize = 10.sp, color = AppColors.TextPrimary,
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(Color.White)
                        .padding(horizontal = 4.dp, vertical = 2.dp))
            }
        }

        // Vehicle type area
        Column(modifier = Modifier.weight(1f)) {
            Text("${booking.label()} · ${booking.timeText()}", modifier = Modifier.padding(12.dp))
            // Header
            Text(
                text = "请至少勾选一种车型",
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                color = AppColors.TextPrimary,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
            )
            if (preparedQuote == null) {
                Text(
                    text = "当前起点或终点缺少可验证坐标，请重新选择地点",
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }

            // Category tabs
            ScrollableTabRow(
                selectedTabIndex = selectedCategoryTab,
                containerColor = Color.White,
                contentColor = AppColors.TextPrimary,
                edgePadding = 8.dp,
                indicator = {},
                divider = {}
            ) {
                categories.forEachIndexed { index, cat ->
                    val selected = selectedCategoryTab == index
                    Tab(
                        selected = selected,
                        onClick = { selectedCategoryTab = index },
                        text = {
                            Text(
                                cat, fontSize = 13.sp,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                color = if (selected) AppColors.TextPrimary else AppColors.TextSecondary
                            )
                        }
                    )
                }
            }

            Divider(color = AppColors.Divider)

            // Vehicle list
            LazyColumn(modifier = Modifier.weight(1f)) {
                items(filteredVehicles) { vehicle ->
                    val product = preparedQuote?.products?.firstOrNull {
                        it.productCategory == "vehicle_${vehicle.id}"
                    }
                    val isSelected = selectedVehicleIds.contains(vehicle.id)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                selectedVehicleIds = if (isSelected) {
                                    selectedVehicleIds - vehicle.id
                                } else {
                                    selectedVehicleIds + vehicle.id
                                }
                            }
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // Vehicle icon
                        Text("\uD83D\uDE97", fontSize = 28.sp)
                        Spacer(modifier = Modifier.width(12.dp))

                        // Vehicle info
                        Column(modifier = Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(vehicle.name, fontSize = 15.sp,
                                    fontWeight = FontWeight.Medium, color = AppColors.TextPrimary)
                                if (vehicle.description.isNotEmpty()) {
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(vehicle.description, fontSize = 11.sp,
                                        color = AppColors.TextSecondary)
                                }
                            }
                            Text("${vehicle.waitTime}", fontSize = 12.sp,
                                color = AppColors.TextSecondary)
                        }

                        // Price
                        Column(horizontalAlignment = Alignment.End) {
                            Row(verticalAlignment = Alignment.Bottom) {
                                Text("预估", fontSize = 11.sp, color = AppColors.TextSecondary)
                                Text("¥${product?.priceText ?: "--"}", fontSize = 18.sp,
                                    fontWeight = FontWeight.Bold, color = AppColors.TextPrimary)
                            }
                        }

                        Spacer(modifier = Modifier.width(8.dp))

                        // Checkbox
                        Checkbox(
                            checked = isSelected,
                            onCheckedChange = { checked ->
                                selectedVehicleIds = if (checked) selectedVehicleIds + vehicle.id
                                else selectedVehicleIds - vehicle.id
                            },
                            colors = CheckboxDefaults.colors(checkedColor = AppColors.Primary)
                        )
                    }
                    Divider(color = AppColors.Divider, modifier = Modifier.padding(start = 56.dp))
                }
            }
        }

        // Bottom bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color.White)
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Price summary
            val selectedProducts = preparedQuote?.products.orEmpty().filter { product ->
                product.productCategory.removePrefix("vehicle_").toIntOrNull() in selectedVehicleIds
            }
            val selectedProduct = selectedProducts.minByOrNull { it.price }

            Column(modifier = Modifier.weight(1f)) {
                if (selectedProduct != null) {
                    Text("最低预估¥${selectedProduct.priceText}", fontSize = 16.sp,
                        fontWeight = FontWeight.Bold, color = AppColors.TextPrimary)
                } else {
                    Text("至少选1种车型", fontSize = 14.sp, color = AppColors.TextSecondary)
                }
            }

            // Call button
            Button(
                onClick = { showOrderDialog = true },
                enabled = selectedVehicleIds.isNotEmpty() && preparedQuote != null && !submitting,
                colors = ButtonDefaults.buttonColors(containerColor = AppColors.Primary),
                shape = RoundedCornerShape(24.dp),
                modifier = Modifier.height(48.dp)
            ) {
                Text(
                    if (selectedVehicleIds.size == 1) "确认呼叫"
                    else "呼叫${selectedVehicleIds.size}种车型",
                    fontSize = 16.sp, fontWeight = FontWeight.Bold
                )
            }
        }
    }

    // Order confirmation dialog
    if (showOrderDialog) {
        val selectedProducts = preparedQuote?.products.orEmpty().filter { product ->
            product.productCategory.removePrefix("vehicle_").toIntOrNull() in selectedVehicleIds
        }
        val committedProduct = selectedProducts.minByOrNull { it.price }
        val selectedVehicleNames = selectedProducts.joinToString("、") { it.productName }

        AlertDialog(
            onDismissRequest = { showOrderDialog = false },
            title = { Text("确认呼叫") },
            text = {
                Column {
                    Text("从: $fromName")
                    Text("到: $toName")
                    Text("车型: ${selectedVehicleNames.ifBlank { "未选择" }}")
                    Text("最低预估价格: ¥${committedProduct?.priceText ?: "--"}")
                    orderError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val quote = preparedQuote ?: return@Button
                        if (committedProduct == null) return@Button
                        submitting = true
                        orderError = null
                        scope.launch {
                            runCatching {
                                withContext(Dispatchers.IO) {
                                    rideDomain.createOrderFromPreparedQuote(
                                        quote = quote,
                                        booking = booking,
                                        requestId = requestId,
                                        productCategories = selectedProducts.joinToString(",") {
                                            it.productCategory
                                        },
                                    )
                                }
                            }.onSuccess { result ->
                                val orderId = result.getJSONObject("structuredContent").getString("orderId")
                                showOrderDialog = false
                                submitting = false
                                navController.navigate("ride_in_progress/$orderId") {
                                    popUpTo("home") { inclusive = false }
                                }
                            }.onFailure { failure ->
                                orderError = "叫车失败：${failure.message ?: "请稍后重试"}"
                                submitting = false
                            }
                        }
                    },
                    enabled = committedProduct != null && !submitting,
                    colors = ButtonDefaults.buttonColors(containerColor = AppColors.Primary)
                ) {
                    Text(if (submitting) "正在叫车…" else "确认")
                }
            },
            dismissButton = {
                TextButton(onClick = { showOrderDialog = false }) {
                    Text("取消")
                }
            }
        )
    }
}
