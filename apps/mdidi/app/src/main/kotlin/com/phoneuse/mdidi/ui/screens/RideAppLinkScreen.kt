package com.phoneuse.mdidi.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.phoneuse.mdidi.app.RideLinkRequest
import com.phoneuse.mdidi.data.RidePoint
import com.phoneuse.mdidi.data.RideLocationResolver
import com.phoneuse.mdidi.data.RideQuotePolicy
import com.phoneuse.mdidi.data.SeedLoader
import com.phoneuse.mdidi.domain.RideSkillDomainService
import com.phoneuse.mdidi.ui.theme.AppColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Minimal product surface for links returned by taxi_generate_ride_app_link. */
@Composable
@OptIn(ExperimentalComposeUiApi::class)
fun RideAppLinkScreen(navController: NavController, request: RideLinkRequest) {
    val context = LocalContext.current
    val fromPoint = remember(request) { RidePoint(request.fromLatitude, request.fromLongitude) }
    val toPoint = remember(request) { RidePoint(request.toLatitude, request.toLongitude) }
    val locations = remember { SeedLoader.getLocations(context) }
    val from = remember(request, locations) { RideLocationResolver.resolve(fromPoint, locations) }
    val to = remember(request, locations) { RideLocationResolver.resolve(toPoint, locations) }
    val quote = remember(request, from, to) {
        RideQuotePolicy.route(
            fromName = from.name,
            toName = to.name,
            from = from.point,
            to = to.point,
        )
    }
    val products = remember(request, quote) {
        RideQuotePolicy.products(SeedLoader.getVehicleTypes(context), quote)
    }
    val selectedCategory = remember(request, products) {
        request.productCategory ?: products.minByOrNull { it.price }?.productCategory
    }
    val selected = products.firstOrNull { it.productCategory == selectedCategory }
    val scope = rememberCoroutineScope()
    var submitting by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(AppColors.Surface)
            .semantics { testTagsAsResourceId = true }
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("已导入叫车行程", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Text("本地确定性报价，不代表实时路况或商业价格。", color = AppColors.TextSecondary)
        Card(modifier = Modifier.fillMaxWidth().testTag("card_linked_ride_quote")) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("起点  ${from.name}", fontWeight = FontWeight.Medium)
                Text(from.address, color = AppColors.TextSecondary)
                Text("终点  ${to.name}", fontWeight = FontWeight.Medium)
                Text(to.address, color = AppColors.TextSecondary)
                Text("约 ${quote.distanceKm} km · ${quote.durationMinutes} 分钟")
                if (selected != null) {
                    Text("${selected.productName}  预估 ¥${selected.priceText}", fontWeight = FontWeight.Bold)
                } else if (request.productCategory != null) {
                    Text("链接中的车型当前不可用：${request.productCategory}", color = MaterialTheme.colorScheme.error)
                } else {
                    Text("可用车型 ${products.size} 种，最低 ¥${products.minOfOrNull { it.price } ?: 0.0}")
                }
                if (request.productCategory == null) {
                    Text("未指定车型，已选择当前最低价车型。", color = AppColors.TextSecondary)
                }
            }
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Spacer(modifier = Modifier.height(2.dp))
        Button(
            onClick = {
                val product = selected ?: return@Button
                submitting = true
                error = null
                scope.launch {
                    runCatching {
                        withContext(Dispatchers.IO) {
                            RideSkillDomainService(context).createOrderFromVisibleLink(
                                fromName = from.name,
                                fromAddress = from.address,
                                from = from.point,
                                toName = to.name,
                                toAddress = to.address,
                                to = to.point,
                                productCategory = product.productCategory,
                            )
                        }
                    }.onSuccess { result ->
                        val orderId = result.getJSONObject("structuredContent").getString("orderId")
                        navController.navigate("ride_in_progress/$orderId") {
                            popUpTo("home") { inclusive = false }
                        }
                    }.onFailure { failure ->
                        error = "叫车失败：${failure.message ?: "请稍后重试"}"
                        submitting = false
                    }
                }
            },
            enabled = selected != null && !submitting,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("btn_confirm_linked_ride")
                .semantics(mergeDescendants = true) {
                    contentDescription = if (selected == null) {
                        "链接车型不可用"
                    } else {
                        "确认呼叫${selected.productName}，预估${selected.priceText}元"
                    }
                },
        ) {
            Text(
                when {
                    submitting -> "正在叫车…"
                    selected != null -> "确认呼叫${selected.productName}  ¥${selected.priceText}"
                    else -> "链接车型不可用"
                }
            )
        }
        Button(
            onClick = { navController.navigate("home") },
            modifier = Modifier.fillMaxWidth().testTag("btn_linked_ride_home"),
        ) {
            Text("返回首页")
        }
    }
}
