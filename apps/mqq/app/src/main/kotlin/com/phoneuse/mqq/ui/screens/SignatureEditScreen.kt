package com.phoneuse.mqq.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Tag
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Divider
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import com.phoneuse.mqq.data.QQDatabase
import com.phoneuse.mqq.ui.theme.QQColors
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SignatureEditScreen(navController: NavController) {
    val context = LocalContext.current
    val db = remember { QQDatabase(context) }
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    val signatureText = remember { mutableStateOf("") }
    val maxLength = 80

    val hotSignatures = listOf(
        "今天也要加油鸭~",
        "生活不止眼前的苟且",
        "做一个温暖的人",
        "愿你被世界温柔以待",
        "保持热爱 奔赴山海",
        "人间值得",
        "每天进步一点点",
        "心之所向 素履以往",
        "不负韶华 不负卿",
        "星光不负赶路人",
        "温柔且有力量",
        "向阳而生"
    )

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = "",
                        fontSize = 18.sp
                    )
                },
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(
                            imageVector = Icons.Default.ArrowBack,
                            contentDescription = "返回"
                        )
                    }
                },
                actions = {
                    Button(
                        onClick = {
                            val content = signatureText.value.trim()
                            if (content.isNotEmpty()) {
                                db.logEvent("update_signature", payload = content)
                                scope.launch {
                                    snackbarHostState.showSnackbar("个签发布成功")
                                }
                                navController.popBackStack()
                            } else {
                                scope.launch {
                                    snackbarHostState.showSnackbar("请输入个签内容")
                                }
                            }
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = QQColors.Primary
                        ),
                        shape = RoundedCornerShape(20.dp),
                        modifier = Modifier.padding(end = 8.dp)
                    ) {
                        Text(
                            text = "发布",
                            color = Color.White,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color.White,
                    titleContentColor = QQColors.TextPrimary
                )
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        containerColor = Color.White
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
        ) {
            // Text area for signature
            TextField(
                value = signatureText.value,
                onValueChange = { newValue ->
                    if (newValue.length <= maxLength) {
                        signatureText.value = newValue
                    }
                },
                placeholder = {
                    Text(
                        text = "编辑个签，展示我的独特态度",
                        color = QQColors.TextSecondary,
                        fontSize = 16.sp
                    )
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(150.dp)
                    .padding(horizontal = 16.dp),
                textStyle = TextStyle(
                    fontSize = 16.sp,
                    color = QQColors.TextPrimary
                ),
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = Color.Transparent,
                    unfocusedContainerColor = Color.Transparent,
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent,
                    cursorColor = QQColors.Primary
                )
            )

            // Character count
            Text(
                text = "${signatureText.value.length}/$maxLength",
                fontSize = 13.sp,
                color = QQColors.TextSecondary,
                textAlign = TextAlign.End,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
            )

            Spacer(Modifier.height(12.dp))

            // "历史个签 >" link
            Text(
                text = "历史个签 >",
                fontSize = 14.sp,
                color = QQColors.Primary,
                modifier = Modifier
                    .padding(horizontal = 20.dp)
                    .clickable {
                        scope.launch {
                            snackbarHostState.showSnackbar("历史个签功能开发中")
                        }
                    }
            )

            Spacer(Modifier.height(16.dp))
            Divider(color = QQColors.Divider)
            Spacer(Modifier.height(12.dp))

            // Options row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp),
                horizontalArrangement = Arrangement.spacedBy(20.dp)
            ) {
                // # 添加话题
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.clickable {
                        scope.launch {
                            snackbarHostState.showSnackbar("话题功能开发中")
                        }
                    }
                ) {
                    Icon(
                        imageVector = Icons.Default.Tag,
                        contentDescription = "话题",
                        tint = QQColors.TextSecondary,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = "添加话题",
                        fontSize = 13.sp,
                        color = QQColors.TextSecondary
                    )
                }

                // 添加地点
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.clickable {
                        scope.launch {
                            snackbarHostState.showSnackbar("地点功能开发中")
                        }
                    }
                ) {
                    Icon(
                        imageVector = Icons.Default.LocationOn,
                        contentDescription = "地点",
                        tint = QQColors.TextSecondary,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = "添加地点",
                        fontSize = 13.sp,
                        color = QQColors.TextSecondary
                    )
                }

                // 同步到空间
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.clickable {
                        scope.launch {
                            snackbarHostState.showSnackbar("已同步到QQ空间")
                        }
                    }
                ) {
                    Text(
                        text = "\u2705",
                        fontSize = 14.sp
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = "同步到空间",
                        fontSize = 13.sp,
                        color = QQColors.TextSecondary
                    )
                }
            }

            Spacer(Modifier.height(20.dp))
            Divider(color = QQColors.Divider)

            // VIP banner
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xFFFFF8E1))
                    .padding(horizontal = 16.dp, vertical = 14.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "开通超级会员享尊贵体验",
                        fontSize = 14.sp,
                        color = Color(0xFF8D6E00),
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = "立即续费",
                        fontSize = 13.sp,
                        color = Color.White,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier
                            .clip(RoundedCornerShape(16.dp))
                            .background(Color(0xFFFF9800))
                            .clickable {
                                scope.launch {
                                    snackbarHostState.showSnackbar("会员续费功能开发中")
                                }
                            }
                            .padding(horizontal = 14.dp, vertical = 6.dp)
                    )
                }
            }

            Spacer(Modifier.height(16.dp))

            // 热门个签 grid
            Text(
                text = "热门个签",
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                color = QQColors.TextPrimary,
                modifier = Modifier.padding(horizontal = 20.dp)
            )

            Spacer(Modifier.height(12.dp))

            FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                maxItemsInEachRow = 4
            ) {
                hotSignatures.forEach { sig ->
                    Text(
                        text = sig,
                        fontSize = 13.sp,
                        color = QQColors.TextPrimary,
                        modifier = Modifier
                            .clip(RoundedCornerShape(16.dp))
                            .border(
                                width = 1.dp,
                                color = QQColors.Divider,
                                shape = RoundedCornerShape(16.dp)
                            )
                            .clickable {
                                signatureText.value = sig
                            }
                            .padding(horizontal = 14.dp, vertical = 8.dp)
                    )
                }
            }

            Spacer(Modifier.height(32.dp))
        }
    }
}
