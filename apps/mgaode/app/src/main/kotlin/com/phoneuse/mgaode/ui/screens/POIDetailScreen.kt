package com.phoneuse.mgaode.ui.screens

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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import com.phoneuse.mgaode.data.GaodeDatabase
import com.phoneuse.mgaode.data.GeoPoint
import com.phoneuse.mgaode.data.MapQueryPolicy
import com.phoneuse.mgaode.data.Review
import com.phoneuse.mgaode.data.SeedLoader
import com.phoneuse.mgaode.ui.components.FakeMapView
import com.phoneuse.mgaode.ui.location.rememberMapLocation
import com.phoneuse.mgaode.ui.location.sourceLabel
import java.net.URLEncoder

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun POIDetailScreen(navController: NavController, poiId: Int) {
    val context = LocalContext.current
    val poi = remember { SeedLoader.getPOI(context, poiId) } ?: return
    val seedReviews = remember { SeedLoader.getReviewsForPOI(context, poiId) }
    val db = remember { GaodeDatabase(context) }
    val location = rememberMapLocation()
    val distanceText = remember(poi.latitude, poi.longitude, location.point) {
        MapQueryPolicy.formatDistance(MapQueryPolicy.haversineMeters(
            location.point, GeoPoint(poi.latitude, poi.longitude)))
    }
    var isFavorite by remember { mutableStateOf(db.isFavorite(poiId)) }
    var showReviewDialog by remember { mutableStateOf(false) }
    var reviewText by remember { mutableStateOf("") }
    var reviewRating by remember { mutableStateOf(5) }
    val snackbarHostState = remember { SnackbarHostState() }
    var userReviews by remember { mutableStateOf(db.getMyReviews().filter { (it["poi_id"] as Int) == poiId }) }
    val allReviews = seedReviews + userReviews.map { r ->
        Review(
            id = -(r["id"] as Int),
            poiId = poiId,
            userName = "我",
            content = r["content"] as String,
            rating = r["rating"] as Int,
            date = (r["created_at"] as String).take(10)
        )
    }

    // Track browse history
    LaunchedEffect(poiId) {
        db.addBrowseHistory(poiId, poi.name, poi.category)
        db.logEvent("view_poi", "poi", poiId, poi.name)
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text(poi.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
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
        },
        bottomBar = {
            // Bottom action bar
            Surface(tonalElevation = 8.dp) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    OutlinedButton(
                        onClick = { navController.navigate("search") },
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.Search, null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("周边")
                    }
                    OutlinedButton(
                        onClick = {
                            val encodedName = URLEncoder.encode(poi.name, "UTF-8")
                            navController.navigate("route_plan?end=$encodedName")
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.Navigation, null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("导航")
                    }
                    Button(
                        onClick = {
                            val encodedStart = URLEncoder.encode("我的位置", "UTF-8")
                            val encodedEnd = URLEncoder.encode(poi.name, "UTF-8")
                            navController.navigate("route_plan?start=$encodedStart&end=$encodedEnd")
                        },
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2D7CF6))
                    ) {
                        Text("路线")
                    }
                }
            }
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            // Map with POI location
            item {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(180.dp)
                ) {
                    FakeMapView(
                        modifier = Modifier.fillMaxSize(),
                        showLocationDot = true
                    )
                    // POI marker overlay
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Surface(
                                color = Color.White.copy(alpha = 0.9f),
                                shape = RoundedCornerShape(8.dp),
                                shadowElevation = 2.dp
                            ) {
                                Text(poi.name, modifier = Modifier.padding(8.dp, 4.dp), fontSize = 13.sp, color = Color(0xFF2D7CF6))
                            }
                            Icon(Icons.Default.LocationOn, null, modifier = Modifier.size(32.dp), tint = Color(0xFFE53935))
                        }
                    }
                }
            }

            // POI info card
            item {
                Column(modifier = Modifier.padding(16.dp)) {
                    // Name and category
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(poi.name, fontSize = 20.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        IconToggleButton(
                            checked = isFavorite,
                            onCheckedChange = { checked ->
                                if (checked) {
                                    db.addFavorite(poi.id, poi.name, poi.category)
                                } else {
                                    db.removeFavorite(poi.id)
                                }
                                isFavorite = checked
                            },
                            modifier = Modifier.semantics {
                                contentDescription = if (isFavorite) {
                                    "已收藏，点击取消收藏"
                                } else {
                                    "未收藏，点击收藏"
                                }
                                stateDescription = if (isFavorite) "已收藏" else "未收藏"
                            }
                        ) {
                            Icon(
                                if (isFavorite) Icons.Default.Star else Icons.Default.StarBorder,
                                contentDescription = null,
                                tint = if (isFavorite) Color(0xFFFFB300) else Color(0xFF999999)
                            )
                        }
                    }

                    // Tags
                    if (poi.tags.isNotEmpty()) {
                        Row(
                            modifier = Modifier.padding(vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            poi.tags.take(3).forEach { tag ->
                                Surface(
                                    shape = RoundedCornerShape(4.dp),
                                    color = Color(0xFFE8F5E9)
                                ) {
                                    Text(
                                        tag, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                        fontSize = 11.sp, color = Color(0xFF4CAF50)
                                    )
                                }
                            }
                        }
                    }

                    // Rating
                    if (poi.rating > 0) {
                        Row(
                            modifier = Modifier.padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "${poi.rating}",
                                fontSize = 28.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color(0xFF00B67A)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Column {
                                Row {
                                    repeat(5) { i ->
                                        Icon(
                                            Icons.Default.Star,
                                            null,
                                            tint = if (i < poi.rating.toInt()) Color(0xFFFF9800) else Color(0xFFE0E0E0),
                                            modifier = Modifier.size(16.dp)
                                        )
                                    }
                                }
                                Text("${poi.reviewCount}条评价", fontSize = 12.sp, color = Color(0xFF999999))
                            }
                        }
                    }

                    Divider(modifier = Modifier.padding(vertical = 8.dp))

                    // Info rows
                    if (poi.subCategory.isNotEmpty()) {
                        InfoRow(Icons.Default.Category, "分类", poi.subCategory)
                    }
                    InfoRow(Icons.Default.LocationOn, "地址", poi.address)
                    if (poi.phone.isNotEmpty() && poi.phone != "无") {
                        InfoRow(Icons.Default.Phone, "电话", poi.phone)
                    }
                    if (poi.openTime.isNotEmpty()) {
                        InfoRow(Icons.Default.AccessTime, "营业时间", poi.openTime)
                    }
                    if (poi.priceRange.isNotEmpty() && poi.priceRange != "无") {
                        InfoRow(Icons.Default.AttachMoney, "价格", poi.priceRange)
                    }
                    InfoRow(Icons.Default.NearMe, "直线距离", distanceText)
                    Text(location.sourceLabel(), fontSize = 12.sp, color = Color.Gray)
                }
            }

            // Divider
            item {
                Spacer(modifier = Modifier.height(8.dp).fillMaxWidth().background(Color(0xFFF5F5F5)))
            }

            // Reviews section
            item {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp, 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("用户评价 (${allReviews.size})", fontSize = 16.sp, fontWeight = FontWeight.Medium)
                    TextButton(onClick = { showReviewDialog = true }) {
                        Icon(Icons.Default.Edit, null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("写评价")
                    }
                }
            }

            if (allReviews.isEmpty()) {
                item {
                    Text(
                        "暂无评价，来写第一条吧",
                        modifier = Modifier.padding(16.dp),
                        color = Color(0xFF999999), fontSize = 14.sp
                    )
                }
            } else {
                items(allReviews.take(15)) { review ->
                    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Surface(
                                shape = CircleShape,
                                color = Color(0xFFE0E0E0),
                                modifier = Modifier.size(32.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Text(review.userName.take(1), fontSize = 14.sp)
                                }
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            Column {
                                Text(review.userName, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                                Row {
                                    repeat(5) { i ->
                                        Icon(
                                            Icons.Default.Star,
                                            null,
                                            tint = if (i < review.rating) Color(0xFFFF9800) else Color(0xFFE0E0E0),
                                            modifier = Modifier.size(12.dp)
                                        )
                                    }
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(review.date, fontSize = 11.sp, color = Color(0xFFBBBBBB))
                                }
                            }
                        }
                        Text(
                            review.content,
                            modifier = Modifier.padding(start = 40.dp, top = 4.dp),
                            fontSize = 14.sp, color = Color(0xFF333333)
                        )
                        Divider(modifier = Modifier.padding(top = 8.dp, start = 40.dp))
                    }
                }
            }

            item { Spacer(modifier = Modifier.height(16.dp)) }
        }
    }

    // Write review dialog
    if (showReviewDialog) {
        AlertDialog(
            onDismissRequest = { showReviewDialog = false },
            title = { Text("写评价 - ${poi.name}") },
            text = {
                Column {
                    Text("评分", fontSize = 14.sp)
                    Row(modifier = Modifier.padding(vertical = 8.dp)) {
                        (1..5).forEach { star ->
                            IconButton(onClick = { reviewRating = star }, modifier = Modifier.size(36.dp)) {
                                Icon(
                                    Icons.Default.Star,
                                    null,
                                    tint = if (star <= reviewRating) Color(0xFFFF9800) else Color(0xFFE0E0E0),
                                    modifier = Modifier.size(28.dp)
                                )
                            }
                        }
                    }
                    OutlinedTextField(
                        value = reviewText,
                        onValueChange = { reviewText = it },
                        placeholder = { Text("分享你的体验...") },
                        modifier = Modifier.fillMaxWidth().height(120.dp),
                        maxLines = 5
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (reviewText.isNotBlank()) {
                        db.addReview(poi.id, poi.name, reviewText.trim(), reviewRating)
                        db.logEvent("write_review", "poi", poi.id, "$reviewRating|${reviewText.trim()}")
                        userReviews = db.getMyReviews().filter { (it["poi_id"] as Int) == poiId }
                        showReviewDialog = false
                        reviewText = ""
                        reviewRating = 5
                    }
                }) {
                    Text("提交")
                }
            },
            dismissButton = {
                TextButton(onClick = { showReviewDialog = false }) {
                    Text("取消")
                }
            }
        )
    }
}

@Composable
private fun InfoRow(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
        verticalAlignment = Alignment.Top
    ) {
        Icon(icon, label, tint = Color(0xFF999999), modifier = Modifier.size(18.dp))
        Spacer(modifier = Modifier.width(8.dp))
        Text(label, fontSize = 13.sp, color = Color(0xFF999999), modifier = Modifier.width(56.dp))
        Text(value, fontSize = 14.sp, color = Color(0xFF333333), modifier = Modifier.weight(1f))
    }
}
