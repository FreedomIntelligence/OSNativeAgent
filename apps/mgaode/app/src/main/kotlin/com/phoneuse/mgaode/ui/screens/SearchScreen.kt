package com.phoneuse.mgaode.ui.screens

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import com.phoneuse.mgaode.data.GaodeDatabase
import com.phoneuse.mgaode.data.SeedLoader
import java.net.URLEncoder

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SearchScreen(navController: NavController) {
    val context = LocalContext.current
    val db = remember { GaodeDatabase(context) }
    var query by remember { mutableStateOf("") }
    var history by remember { mutableStateOf(db.getSearchHistory()) }
    val pois = remember { SeedLoader.getPOIs(context) }
    val focusRequester = remember { FocusRequester() }

    val suggestions = if (query.length >= 1) {
        pois.filter {
            it.name.lowercase().contains(query.lowercase()) ||
            it.category.contains(query) ||
            it.subCategory.contains(query)
        }.take(8)
    } else emptyList()

    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
    }

    Column(modifier = Modifier.fillMaxSize().background(Color.White)) {
        // Top bar with search input
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = { navController.popBackStack() }) {
                Icon(Icons.Default.ArrowBack, "返回")
            }
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier
                    .weight(1f)
                    .focusRequester(focusRequester),
                placeholder = { Text("搜索地点、公交、地铁") },
                singleLine = true,
                shape = RoundedCornerShape(24.dp),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = {
                    if (query.isNotBlank()) {
                        db.addSearchHistory(query.trim())
                        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
                        navController.navigate("search_results/$encoded")
                    }
                }),
                trailingIcon = {
                    if (query.isNotEmpty()) {
                        IconButton(onClick = { query = "" }) {
                            Icon(Icons.Default.Clear, "清除")
                        }
                    }
                }
            )
            TextButton(onClick = {
                if (query.isNotBlank()) {
                    db.addSearchHistory(query.trim())
                    val encoded = URLEncoder.encode(query.trim(), "UTF-8")
                    navController.navigate("search_results/$encoded")
                }
            }) {
                Text("搜索", color = Color(0xFF2D7CF6))
            }
        }

        Divider()

        LazyColumn(modifier = Modifier.fillMaxSize()) {
            // Suggestions
            if (suggestions.isNotEmpty()) {
                item {
                    Text(
                        "搜索建议",
                        modifier = Modifier.padding(16.dp, 12.dp, 16.dp, 4.dp),
                        fontSize = 13.sp, color = Color(0xFF999999)
                    )
                }
                items(suggestions) { poi ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { navController.navigate("poi/${poi.id}") }
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Default.LocationOn, null, tint = Color(0xFF999999), modifier = Modifier.size(20.dp))
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(poi.name, fontSize = 15.sp)
                            Text(poi.address, fontSize = 12.sp, color = Color(0xFF999999), maxLines = 1)
                        }
                        Text(poi.distance, fontSize = 12.sp, color = Color(0xFF999999))
                    }
                }
                item { Divider(modifier = Modifier.padding(horizontal = 16.dp)) }
            }

            // Search history
            if (history.isNotEmpty() && query.isEmpty()) {
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(16.dp, 12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("搜索历史", fontSize = 14.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Medium)
                        TextButton(onClick = {
                            db.clearSearchHistory()
                            history = emptyList()
                        }) {
                            Text("清空历史记录", fontSize = 12.sp, color = Color(0xFF999999))
                        }
                    }
                }
                items(history) { h ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                query = h
                                db.addSearchHistory(h)
                                val encoded = URLEncoder.encode(h, "UTF-8")
                                navController.navigate("search_results/$encoded")
                            }
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Default.History, null, tint = Color(0xFF999999), modifier = Modifier.size(20.dp))
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(h, fontSize = 15.sp)
                    }
                }
            }

            // Hot searches when empty
            if (query.isEmpty() && history.isEmpty()) {
                item {
                    Text(
                        "热门搜索",
                        modifier = Modifier.padding(16.dp, 12.dp),
                        fontSize = 14.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Medium
                    )
                }
                val hotSearches = listOf("故宫博物院", "海底捞", "加油站", "停车场", "酒店", "地铁站", "医院", "超市", "全聚德", "西湖", "三里屯", "协和医院")
                item {
                    FlowRow(
                        modifier = Modifier.padding(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        hotSearches.forEach { hs ->
                            SuggestionChip(
                                onClick = {
                                    query = hs
                                    db.addSearchHistory(hs)
                                    val encoded = URLEncoder.encode(hs, "UTF-8")
                                    navController.navigate("search_results/$encoded")
                                },
                                label = { Text(hs, fontSize = 13.sp) }
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FlowRow(
    modifier: Modifier = Modifier,
    horizontalArrangement: Arrangement.Horizontal = Arrangement.Start,
    verticalArrangement: Arrangement.Vertical = Arrangement.Top,
    content: @Composable () -> Unit
) {
    androidx.compose.foundation.layout.FlowRow(
        modifier = modifier,
        horizontalArrangement = horizontalArrangement,
        content = { content() }
    )
}
