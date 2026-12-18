package com.phoneuse.mgaode.ui.location

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.phoneuse.mgaode.data.LocationFallbackReason
import com.phoneuse.mgaode.data.LocationOrigin
import com.phoneuse.mgaode.data.MapLocation
import com.phoneuse.mgaode.data.SeedLocation
import com.phoneuse.mgaode.location.AndroidLocationSource

@Composable
fun rememberMapLocation(requestPermission: Boolean = true): MapLocation {
    val context = LocalContext.current
    val source = remember(context.applicationContext) { AndroidLocationSource(context.applicationContext) }
    var permissionGeneration by remember { mutableStateOf(0) }
    var location by remember {
        mutableStateOf(SeedLocation.fallback(LocationFallbackReason.PERMISSION_REQUIRED))
    }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        permissionGeneration += 1
    }

    LaunchedEffect(requestPermission) {
        if (requestPermission && !source.hasLocationPermission()) {
            permissionLauncher.launch(
                arrayOf(
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                    Manifest.permission.ACCESS_FINE_LOCATION,
                ),
            )
        }
    }

    DisposableEffect(source, permissionGeneration, requestPermission) {
        val cancel = if (requestPermission || source.hasLocationPermission()) {
            source.observe { location = it }
        } else {
            location = SeedLocation.fallback(LocationFallbackReason.PERMISSION_REQUIRED)
            ({})
        }
        onDispose { cancel() }
    }
    return location
}

fun MapLocation.sourceLabel(): String = when (origin) {
    LocationOrigin.FRAMEWORK -> buildString {
        append("系统定位")
        provider?.takeIf(String::isNotBlank)?.let { append(" · ").append(it) }
        accuracyMeters?.let { append(" · ±").append(it.toInt()).append("米") }
    }
    LocationOrigin.GEO_DEEP_LINK -> "地图链接指定位置"
    LocationOrigin.SEED_FALLBACK -> when (fallbackReason) {
        LocationFallbackReason.PERMISSION_REQUIRED -> "默认北京中心 · 未授予定位权限"
        LocationFallbackReason.PROVIDER_DISABLED -> "默认北京中心 · 系统定位已关闭"
        LocationFallbackReason.NO_FIX -> "默认北京中心 · 暂无定位 fix"
        LocationFallbackReason.FRAMEWORK_ERROR -> "默认北京中心 · 定位读取失败"
        null -> "默认北京中心"
    }
}
