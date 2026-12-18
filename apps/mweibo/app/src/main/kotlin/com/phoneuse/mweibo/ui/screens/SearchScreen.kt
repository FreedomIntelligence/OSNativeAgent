package com.phoneuse.mweibo.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import com.phoneuse.mweibo.data.SeedLoader
import com.phoneuse.mweibo.ui.theme.WeiboColors

@Composable
fun SearchScreen(navController: NavController) {
    val context = LocalContext.current
    val hotSearches = remember { SeedLoader.getHotSearches(context) }
    var query by remember { mutableStateOf("") }

    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        // Search bar
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { navController.popBackStack() }) {
                Icon(Icons.Default.ArrowBack, contentDescription = "返回")
            }
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text("搜索微博、用户、话题", fontSize = 14.sp) },
                modifier = Modifier.weight(1f).height(48.dp),
                shape = RoundedCornerShape(24.dp),
                singleLine = true,
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(20.dp)) }
            )
            Spacer(modifier = Modifier.width(8.dp))
            Button(
                onClick = {
                    if (query.isNotBlank()) {
                        navController.navigate("search_results/${query.trim()}")
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = WeiboColors.Primary),
                shape = RoundedCornerShape(24.dp)
            ) {
                Text("搜索")
            }
        }

        Spacer(modifier = Modifier.height(16.dp))
        Text("微博热搜", fontSize = 18.sp, fontWeight = FontWeight.Bold)
        Spacer(modifier = Modifier.height(8.dp))

        LazyColumn {
            itemsIndexed(hotSearches) { index, item ->
                Row(
                    modifier = Modifier.fillMaxWidth().clickable {
                        navController.navigate("search_results/${item.title}")
                    }.padding(vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "${item.rank}",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        color = when {
                            index < 3 -> WeiboColors.HotTag
                            else -> WeiboColors.TextSecondary
                        },
                        modifier = Modifier.width(28.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(item.title, fontSize = 15.sp, modifier = Modifier.weight(1f))
                    if (item.tag.isNotEmpty()) {
                        Text(
                            text = item.tag,
                            fontSize = 11.sp,
                            color = Color.White,
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
                Divider(color = WeiboColors.Divider)
            }
        }
    }
}
