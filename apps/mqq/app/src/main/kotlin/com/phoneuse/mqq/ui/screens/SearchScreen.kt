package com.phoneuse.mqq.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.EmojiEmotions
import androidx.compose.material.icons.filled.Group
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Widgets
import androidx.compose.material3.Divider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import com.phoneuse.mqq.ui.theme.QQColors
import java.net.URLEncoder

@Composable
fun SearchScreen(navController: NavController) {
    var query by remember { mutableStateOf("") }
    val focusRequester = remember { FocusRequester() }
    val recentSearches = remember { mutableStateListOf("王五", "周末活动群", "腾讯客服") }

    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.White)
    ) {
        // Top bar: search field + cancel button
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp)
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(36.dp)
                    .background(QQColors.SearchBarBg, RoundedCornerShape(18.dp))
                    .padding(horizontal = 14.dp),
                contentAlignment = Alignment.CenterStart
            ) {
                BasicTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(focusRequester),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(
                        onSearch = {
                            if (query.isNotBlank()) {
                                val encoded = URLEncoder.encode(query.trim(), "UTF-8")
                                navController.navigate("search_results/$encoded")
                            }
                        }
                    ),
                    decorationBox = { innerTextField ->
                        if (query.isEmpty()) {
                            Text(
                                "搜索",
                                color = QQColors.TextSecondary,
                                fontSize = 14.sp
                            )
                        }
                        innerTextField()
                    }
                )
            }
            Spacer(Modifier.width(8.dp))
            if (query.isNotBlank()) {
                TextButton(onClick = {
                    val encoded = URLEncoder.encode(query.trim(), "UTF-8")
                    navController.navigate("search_results/$encoded")
                }) {
                    Text("搜索", color = QQColors.Primary, fontSize = 15.sp)
                }
            }
            TextButton(onClick = { navController.popBackStack() }) {
                Text("取消", color = QQColors.TextPrimary, fontSize = 15.sp)
            }
        }

        Divider(color = QQColors.Divider)

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
        ) {
            // "问元宝" link
            Spacer(Modifier.height(16.dp))
            Text(
                "问元宝",
                color = QQColors.Primary,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.clickable {
                    navController.navigate("search_results/${URLEncoder.encode("元宝", "UTF-8")}")
                }
            )

            // "搜索指定内容" section
            Spacer(Modifier.height(24.dp))
            Text(
                "搜索指定内容",
                color = QQColors.TextPrimary,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold
            )
            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                SearchCategoryItem(
                    icon = Icons.Default.Person,
                    label = "找人/群",
                    onClick = {
                        if (query.isNotBlank()) {
                            val encoded = URLEncoder.encode(query.trim(), "UTF-8")
                            navController.navigate("search_results/$encoded")
                        }
                    }
                )
                SearchCategoryItem(
                    icon = Icons.Default.EmojiEmotions,
                    label = "表情",
                    onClick = {
                        navController.navigate("search_results/${URLEncoder.encode("表情", "UTF-8")}")
                    }
                )
                SearchCategoryItem(
                    icon = Icons.Default.Widgets,
                    label = "小程序",
                    onClick = {
                        navController.navigate("search_results/${URLEncoder.encode("小程序", "UTF-8")}")
                    }
                )
            }

            // "最近搜索" section
            if (recentSearches.isNotEmpty()) {
                Spacer(Modifier.height(24.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "最近搜索",
                        color = QQColors.TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold
                    )
                    IconButton(onClick = { recentSearches.clear() }) {
                        Icon(
                            Icons.Default.Delete,
                            contentDescription = "清除搜索记录",
                            tint = QQColors.TextSecondary,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
                Spacer(Modifier.height(4.dp))
                recentSearches.forEach { term ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                val encoded = URLEncoder.encode(term, "UTF-8")
                                navController.navigate("search_results/$encoded")
                            }
                            .padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Default.Group,
                            contentDescription = null,
                            tint = QQColors.TextSecondary,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(12.dp))
                        Text(
                            term,
                            color = QQColors.TextPrimary,
                            fontSize = 15.sp
                        )
                    }
                    Divider(color = QQColors.Divider)
                }
            }

            // "按住说话" button at bottom
            Spacer(Modifier.height(32.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(40.dp)
                    .background(QQColors.SearchBarBg, RoundedCornerShape(20.dp)),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    "按住说话",
                    color = QQColors.TextSecondary,
                    fontSize = 14.sp
                )
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun SearchCategoryItem(icon: ImageVector, label: String, onClick: () -> Unit) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.clickable(onClick = onClick)
    ) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .background(QQColors.Surface, RoundedCornerShape(12.dp)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                icon,
                contentDescription = label,
                tint = QQColors.Primary,
                modifier = Modifier.size(24.dp)
            )
        }
        Spacer(Modifier.height(6.dp))
        Text(label, color = QQColors.TextSecondary, fontSize = 12.sp)
    }
}
