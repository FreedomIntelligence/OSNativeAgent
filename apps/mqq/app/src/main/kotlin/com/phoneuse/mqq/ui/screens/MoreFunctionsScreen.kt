package com.phoneuse.mqq.ui.screens

import android.widget.Toast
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.Divider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import com.phoneuse.mqq.ui.theme.QQColors

private data class FunctionItem(
    val emoji: String,
    val label: String
)

@Composable
fun MoreFunctionsScreen(navController: NavController) {
    val context = LocalContext.current
    val scrollState = rememberScrollState()

    val dynamicFunctions = listOf(
        FunctionItem("\uD83C\uDF0D", "空间动态"),
        FunctionItem("\uD83C\uDFAE", "游戏中心"),
        FunctionItem("\uD83D\uDD79\uFE0F", "小游戏"),
        FunctionItem("\uD83D\uDCDA", "小说与动漫"),
        FunctionItem("\uD83C\uDF31", "元梦农场"),
        FunctionItem("\uD83D\uDED2", "购物")
    )

    val moreFunctions = listOf(
        FunctionItem("\uD83D\uDC65", "结伴与附近"),
        FunctionItem("\uD83C\uDFC3", "运动"),
        FunctionItem("\uD83C\uDF1F", "次元市集"),
        FunctionItem("\uD83D\uDCF9", "微视"),
        FunctionItem("\uD83C\uDFB5", "音乐"),
        FunctionItem("\uD83D\uDCF0", "腾讯新闻"),
        FunctionItem("\uD83D\uDCFA", "腾讯视频"),
        FunctionItem("\uD83D\uDCC4", "腾讯文档")
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(QQColors.Surface)
    ) {
        // Top bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color.White)
                .padding(horizontal = 4.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = { navController.popBackStack() }) {
                Icon(
                    imageVector = Icons.Default.ArrowBack,
                    contentDescription = "返回",
                    tint = QQColors.TextPrimary
                )
            }
            Text(
                text = "更多",
                fontSize = 17.sp,
                color = QQColors.TextPrimary,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f),
                textAlign = TextAlign.Center
            )
            Text(
                text = "管理",
                fontSize = 14.sp,
                color = QQColors.Primary,
                modifier = Modifier
                    .clickable {
                        Toast.makeText(context, "功能管理", Toast.LENGTH_SHORT).show()
                    }
                    .padding(horizontal = 16.dp)
            )
        }

        Divider(color = QQColors.Divider, thickness = 0.5.dp)

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(scrollState)
        ) {
            Spacer(Modifier.height(12.dp))

            // Dynamic functions section
            SectionHeader(title = "动态功能")
            Spacer(Modifier.height(8.dp))
            FunctionGrid(
                items = dynamicFunctions,
                onItemClick = { item ->
                    Toast.makeText(context, "${item.label}功能开发中", Toast.LENGTH_SHORT).show()
                }
            )

            Spacer(Modifier.height(20.dp))

            // More functions section
            SectionHeader(title = "更多功能")
            Spacer(Modifier.height(8.dp))
            FunctionGrid(
                items = moreFunctions,
                onItemClick = { item ->
                    Toast.makeText(context, "${item.label}功能开发中", Toast.LENGTH_SHORT).show()
                }
            )

            Spacer(Modifier.height(32.dp))
        }
    }
}

@Composable
private fun SectionHeader(title: String) {
    Text(
        text = title,
        fontSize = 13.sp,
        color = QQColors.TextSecondary,
        fontWeight = FontWeight.Medium,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
    )
}

@Composable
private fun FunctionGrid(
    items: List<FunctionItem>,
    onItemClick: (FunctionItem) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color.White)
            .padding(vertical = 12.dp)
    ) {
        // Arrange items in rows of 4
        val rows = items.chunked(4)
        rows.forEachIndexed { rowIndex, rowItems ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                rowItems.forEach { item ->
                    FunctionGridItem(
                        item = item,
                        onClick = { onItemClick(item) },
                        modifier = Modifier.weight(1f)
                    )
                }
                // Fill remaining space if row is not full
                val emptySlots = 4 - rowItems.size
                repeat(emptySlots) {
                    Spacer(Modifier.weight(1f))
                }
            }
            if (rowIndex < rows.size - 1) {
                Spacer(Modifier.height(16.dp))
            }
        }
    }
}

@Composable
private fun FunctionGridItem(
    item: FunctionItem,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .clickable { onClick() }
            .padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .background(QQColors.Surface, RoundedCornerShape(12.dp)),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = item.emoji,
                fontSize = 24.sp
            )
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = item.label,
            fontSize = 12.sp,
            color = QQColors.TextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center
        )
    }
}
