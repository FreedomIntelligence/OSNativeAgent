package com.phoneuse.mweibo.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import org.json.JSONObject

/**
 * 通用纯文本展示页 — 用于用户协议、隐私政策等长文本。
 *
 * 从 seed.json 的 settings.text_pages.{contentKey} 读取内容。
 * NavGraph 注册: composable("text_content/{key}") { TextContentScreen(navController, key) }
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TextContentScreen(navController: NavController, contentKey: String) {
    val context = LocalContext.current

    val (title, content) = remember {
        try {
            val json = context.assets.open("seed.json").bufferedReader().readText()
            val settings = JSONObject(json).optJSONObject("settings")
            val textPages = settings?.optJSONObject("text_pages")
            val text = textPages?.optString(contentKey, "") ?: ""
            val displayTitle = when (contentKey) {
                "user_agreement" -> "用户协议"
                "privacy_policy" -> "隐私政策"
                "about" -> "关于"
                else -> contentKey.replace("_", " ")
                    .replaceFirstChar { it.uppercase() }
            }
            Pair(displayTitle, text)
        } catch (e: Exception) {
            Pair(contentKey, "内容加载失败")
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title, fontWeight = FontWeight.Bold) },
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "返回")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.White)
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp)
        ) {
            Text(
                text = content.ifEmpty { "暂无内容" },
                fontSize = 14.sp,
                color = Color(0xFF333333),
                lineHeight = 22.sp
            )
        }
    }
}
