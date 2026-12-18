package com.phoneuse.mdidi.ui.screens

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import android.widget.Toast
import com.phoneuse.mdidi.ui.theme.AppColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HelpCallScreen(navController: NavController) {
    val context = LocalContext.current
    var passengerPhone by remember { mutableStateOf("") }
    var passengerName by remember { mutableStateOf("") }

    // Listen for pickup location changes from LocationSearchScreen
    val selectedFromName by navController.currentBackStackEntry
        ?.savedStateHandle?.getStateFlow<String?>("from_name", null)
        ?.collectAsState() ?: remember { mutableStateOf(null) }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                title = { Text("帮人叫车", fontWeight = FontWeight.Medium) },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.White)
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .background(Color.White)
                .padding(16.dp)
        ) {
            // Info banner
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0xFFFFF3E0))
                    .padding(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Filled.Info, contentDescription = null,
                    tint = AppColors.Primary, modifier = Modifier.size(20.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text("帮亲友叫车，输入乘车人手机号，司机将联系乘车人",
                    fontSize = 13.sp, color = AppColors.TextSecondary)
            }

            Spacer(modifier = Modifier.height(24.dp))

            // Passenger name
            Text("乘车人姓名", fontSize = 14.sp, color = AppColors.TextSecondary)
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedTextField(
                value = passengerName,
                onValueChange = { passengerName = it },
                placeholder = { Text("请输入乘车人姓名") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )

            Spacer(modifier = Modifier.height(16.dp))

            // Passenger phone
            Text("乘车人手机号", fontSize = 14.sp, color = AppColors.TextSecondary)
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedTextField(
                value = passengerPhone,
                onValueChange = { passengerPhone = it.filter { c -> c.isDigit() }.take(11) },
                placeholder = { Text("请输入乘车人手机号") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                leadingIcon = { Text("+86", fontSize = 14.sp, color = AppColors.TextSecondary) }
            )

            Spacer(modifier = Modifier.height(24.dp))

            // Pickup & destination
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(AppColors.Surface)
                    .padding(16.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { navController.navigate("location_search/from") }
                        .padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(modifier = Modifier.size(8.dp).clip(RoundedCornerShape(4.dp)).background(AppColors.Green))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = if (selectedFromName != null) "从 ${selectedFromName} 上车" else "选择上车点",
                        fontSize = 15.sp,
                        color = if (selectedFromName != null) AppColors.TextPrimary else AppColors.TextSecondary
                    )
                    Spacer(modifier = Modifier.weight(1f))
                    Icon(Icons.Filled.ChevronRight, contentDescription = null,
                        tint = AppColors.TextSecondary, modifier = Modifier.size(16.dp))
                }
                Divider(color = AppColors.Divider)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { navController.navigate("location_search/to") }
                        .padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(modifier = Modifier.size(8.dp).clip(RoundedCornerShape(4.dp)).background(AppColors.Primary))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("选择目的地", fontSize = 15.sp, color = AppColors.TextSecondary)
                    Spacer(modifier = Modifier.weight(1f))
                    Icon(Icons.Filled.ChevronRight, contentDescription = null,
                        tint = AppColors.TextSecondary, modifier = Modifier.size(16.dp))
                }
            }

            Spacer(modifier = Modifier.height(32.dp))

            Button(
                onClick = {
                    if (passengerPhone.length < 11) {
                        Toast.makeText(context, "请输入正确的手机号", Toast.LENGTH_SHORT).show()
                    } else {
                        navController.navigate("location_search/to")
                    }
                },
                modifier = Modifier.fillMaxWidth().height(48.dp),
                colors = ButtonDefaults.buttonColors(containerColor = AppColors.Primary),
                shape = RoundedCornerShape(24.dp)
            ) {
                Text("帮TA叫车", fontSize = 16.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}
