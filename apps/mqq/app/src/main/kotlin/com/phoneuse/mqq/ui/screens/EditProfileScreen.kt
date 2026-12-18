package com.phoneuse.mqq.ui.screens

import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material3.Divider
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import com.phoneuse.mqq.data.QQDatabase
import com.phoneuse.mqq.data.SeedLoader
import com.phoneuse.mqq.ui.theme.QQColors
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditProfileScreen(navController: NavController) {
    val context = LocalContext.current
    val db = remember { QQDatabase(context) }
    val currentUser = remember { SeedLoader.getCurrentUser(context) }
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    val companyText = remember { mutableStateOf("") }
    val selectedLocation = remember { mutableStateOf(currentUser.location) }
    val emailText = remember { mutableStateOf("") }
    val showLocationSheet = remember { mutableStateOf(false) }

    val provinces = listOf("北京", "上海", "广东", "浙江", "四川", "湖北")

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = "编辑资料",
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Medium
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
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color.White,
                    titleContentColor = QQColors.TextPrimary
                )
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        containerColor = QQColors.Surface
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
        ) {
            Spacer(Modifier.height(8.dp))

            // 个性标签
            EditProfileNavItem(
                label = "个性标签",
                value = "添加标签",
                valueColor = QQColors.TextSecondary,
                onClick = {
                    scope.launch {
                        snackbarHostState.showSnackbar("个性标签功能开发中")
                    }
                }
            )
            EditProfileDivider()

            // 精选照片
            EditProfileNavItem(
                label = "精选照片",
                value = "添加照片",
                valueColor = QQColors.TextSecondary,
                onClick = {
                    scope.launch {
                        snackbarHostState.showSnackbar("精选照片功能开发中")
                    }
                }
            )

            Spacer(Modifier.height(16.dp))

            // 教育经历 section header
            Text(
                text = "教育经历",
                fontSize = 13.sp,
                color = QQColors.TextSecondary,
                modifier = Modifier.padding(start = 20.dp, bottom = 8.dp)
            )

            EditProfileActionItem(
                label = "添加大学",
                onClick = {
                    scope.launch {
                        snackbarHostState.showSnackbar("添加大学功能开发中")
                    }
                }
            )
            EditProfileDivider()

            EditProfileActionItem(
                label = "添加中学",
                onClick = {
                    scope.launch {
                        snackbarHostState.showSnackbar("添加中学功能开发中")
                    }
                }
            )
            EditProfileDivider()

            EditProfileActionItem(
                label = "添加小学",
                onClick = {
                    scope.launch {
                        snackbarHostState.showSnackbar("添加小学功能开发中")
                    }
                }
            )

            Spacer(Modifier.height(16.dp))

            // 公司
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 12.dp)
            ) {
                Text(
                    text = "公司",
                    fontSize = 14.sp,
                    color = QQColors.TextSecondary
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = companyText.value,
                    onValueChange = { newValue ->
                        companyText.value = newValue
                        db.logEvent("edit_profile", payload = "公司=$newValue")
                    },
                    placeholder = {
                        Text(
                            text = "填写公司，发现同事",
                            color = QQColors.TextSecondary,
                            fontSize = 15.sp
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = QQColors.Primary,
                        unfocusedBorderColor = QQColors.Divider,
                        cursorColor = QQColors.Primary
                    )
                )
            }

            EditProfileDivider()

            // 所在地
            EditProfileNavItem(
                label = "所在地",
                value = selectedLocation.value,
                valueColor = QQColors.TextPrimary,
                onClick = {
                    showLocationSheet.value = true
                }
            )
            EditProfileDivider()

            // 故乡
            EditProfileNavItem(
                label = "故乡",
                value = "选择故乡，发现老乡",
                valueColor = QQColors.TextSecondary,
                onClick = {
                    scope.launch {
                        snackbarHostState.showSnackbar("故乡选择功能开发中")
                    }
                }
            )
            EditProfileDivider()

            // 邮箱
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 12.dp)
            ) {
                Text(
                    text = "邮箱",
                    fontSize = 14.sp,
                    color = QQColors.TextSecondary
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = emailText.value,
                    onValueChange = { newValue ->
                        emailText.value = newValue
                        db.logEvent("edit_profile", payload = "邮箱=$newValue")
                    },
                    placeholder = {
                        Text(
                            text = "填写邮箱地址",
                            color = QQColors.TextSecondary,
                            fontSize = 15.sp
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = QQColors.Primary,
                        unfocusedBorderColor = QQColors.Divider,
                        cursorColor = QQColors.Primary
                    )
                )
            }

            Spacer(Modifier.height(32.dp))
        }

        // Province picker bottom sheet
        if (showLocationSheet.value) {
            val sheetState = rememberModalBottomSheetState()
            ModalBottomSheet(
                onDismissRequest = { showLocationSheet.value = false },
                sheetState = sheetState,
                containerColor = Color.White
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 32.dp)
                ) {
                    Text(
                        text = "选择所在地",
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 16.dp)
                    )
                    Divider(color = QQColors.Divider)
                    provinces.forEach { province ->
                        Text(
                            text = province,
                            fontSize = 16.sp,
                            color = if (province == selectedLocation.value) QQColors.Primary else QQColors.TextPrimary,
                            fontWeight = if (province == selectedLocation.value) FontWeight.Bold else FontWeight.Normal,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    selectedLocation.value = province
                                    showLocationSheet.value = false
                                    db.logEvent(
                                        "edit_profile",
                                        payload = "所在地=$province"
                                    )
                                }
                                .padding(horizontal = 20.dp, vertical = 16.dp)
                        )
                        Divider(color = QQColors.Divider, modifier = Modifier.padding(start = 20.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun EditProfileNavItem(
    label: String,
    value: String,
    valueColor: Color = QQColors.TextPrimary,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            fontSize = 16.sp,
            color = QQColors.TextPrimary
        )
        Spacer(Modifier.weight(1f))
        Text(
            text = value,
            fontSize = 15.sp,
            color = valueColor
        )
        Spacer(Modifier.width(8.dp))
        Icon(
            imageVector = Icons.Default.ChevronRight,
            contentDescription = null,
            tint = QQColors.TextSecondary,
            modifier = Modifier.size(20.dp)
        )
    }
}

@Composable
private fun EditProfileActionItem(
    label: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            fontSize = 16.sp,
            color = QQColors.Primary
        )
        Spacer(Modifier.weight(1f))
        Icon(
            imageVector = Icons.Default.ChevronRight,
            contentDescription = null,
            tint = QQColors.TextSecondary,
            modifier = Modifier.size(20.dp)
        )
    }
}

@Composable
private fun EditProfileDivider() {
    Divider(
        color = QQColors.Divider,
        modifier = Modifier.padding(start = 20.dp)
    )
}
