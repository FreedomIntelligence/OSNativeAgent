package com.phoneuse.mdidi.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import com.phoneuse.mdidi.ui.theme.AppColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ServicePlaceholderScreen(navController: NavController, serviceName: String) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(serviceName) },
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.White)
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier.padding(padding).fillMaxSize(),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Icon(Icons.Filled.Construction, contentDescription = null,
                modifier = Modifier.size(64.dp), tint = AppColors.TextSecondary)
            Spacer(modifier = Modifier.height(16.dp))
            Text(serviceName, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Spacer(modifier = Modifier.height(8.dp))
            Text("功能开发中，敬请期待", fontSize = 14.sp, color = AppColors.TextSecondary)
            Spacer(modifier = Modifier.height(24.dp))
            Button(
                onClick = { navController.popBackStack() },
                colors = ButtonDefaults.buttonColors(containerColor = AppColors.Primary)
            ) {
                Text("返回")
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DriverTabScreen(navController: NavController) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("车主服务") },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.White)
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier.padding(padding).fillMaxSize(),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Icon(Icons.Filled.DriveEta, contentDescription = null,
                modifier = Modifier.size(64.dp), tint = AppColors.Primary)
            Spacer(modifier = Modifier.height(16.dp))
            Text("车主服务专区", fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Spacer(modifier = Modifier.height(8.dp))

            val entries = listOf("滴滴车主服务", "加油", "充电", "洗车", "保养", "卖车", "ETC", "救援")
            entries.chunked(4).forEach { row ->
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly
                ) {
                    row.forEach { name ->
                        TextButton(onClick = { navController.navigate("service_placeholder/$name") }) {
                            Text(name, fontSize = 13.sp)
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
            Button(
                onClick = { navController.navigate("service_placeholder/更多车主服务") },
                colors = ButtonDefaults.buttonColors(containerColor = AppColors.Primary)
            ) {
                Text("更多服务 >")
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TicketsTabScreen(navController: NavController) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("订票") },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.White)
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier.padding(padding).fillMaxSize(),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Icon(Icons.Filled.AirplaneTicket, contentDescription = null,
                modifier = Modifier.size(64.dp), tint = AppColors.Primary)
            Spacer(modifier = Modifier.height(16.dp))
            Text("机票火车票", fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Spacer(modifier = Modifier.height(8.dp))
            Text("一站式出行票务服务", fontSize = 14.sp, color = AppColors.TextSecondary)
            Spacer(modifier = Modifier.height(24.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Button(
                    onClick = { navController.navigate("service_placeholder/火车票") },
                    colors = ButtonDefaults.buttonColors(containerColor = AppColors.Primary)
                ) { Text("火车票") }
                OutlinedButton(onClick = { navController.navigate("service_placeholder/机票") }) {
                    Text("机票")
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DeliveryTabScreen(navController: NavController) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("送货") },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.White)
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier.padding(padding).fillMaxSize(),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Icon(Icons.Filled.LocalShipping, contentDescription = null,
                modifier = Modifier.size(64.dp), tint = AppColors.Primary)
            Spacer(modifier = Modifier.height(16.dp))
            Text("送货服务", fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Spacer(modifier = Modifier.height(8.dp))
            Text("同城配送，安全高效", fontSize = 14.sp, color = AppColors.TextSecondary)
            Spacer(modifier = Modifier.height(24.dp))
            Button(
                onClick = { navController.navigate("service_placeholder/发货") },
                colors = ButtonDefaults.buttonColors(containerColor = AppColors.Primary)
            ) { Text("我要发货") }
        }
    }
}
