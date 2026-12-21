package com.phoneuse.mdidi.location

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.os.CancellationSignal
import com.phoneuse.mdidi.data.RidePoint

data class PickupFix(val point: RidePoint, val accuracyMeters: Float)

/** Foreground Android location, canceled when the user leaves the screen. */
class PickupLocationSource(context: Context) {
    private val context = context.applicationContext
    private val manager = this.context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager

    fun hasPermission(): Boolean = ContextCompat.checkSelfPermission(
        context, Manifest.permission.ACCESS_COARSE_LOCATION,
    ) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    fun request(onResult: (PickupFix?, String?) -> Unit): () -> Unit {
        if (!hasPermission()) {
            onResult(null, "未授予定位权限，请允许定位或手动选择上车点")
            return {}
        }
        val locationManager = manager
        if (locationManager == null || !LocationManagerCompat.isLocationEnabled(locationManager)) {
            onResult(null, "系统定位已关闭，请开启定位或手动选择上车点")
            return {}
        }
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val providers = listOfNotNull(
            LocationManager.GPS_PROVIDER.takeIf { fine }, LocationManager.NETWORK_PROVIDER,
        ).filter { runCatching { locationManager.isProviderEnabled(it) }.getOrDefault(false) }
        if (providers.isEmpty()) {
            onResult(null, "当前没有可用的定位服务，请手动选择上车点")
            return {}
        }
        val handler = Handler(Looper.getMainLooper())
        val signals = providers.map { CancellationSignal() }
        var finished = false
        var remaining = providers.size
        val timeout = Runnable {
            if (!finished) {
                finished = true
                signals.forEach { it.cancel() }
                onResult(null, "暂时无法获取当前位置，请重试或手动选择上车点")
            }
        }
        fun finish(fix: PickupFix?, error: String?) {
            if (finished) return
            finished = true
            handler.removeCallbacks(timeout)
            signals.forEach { it.cancel() }
            onResult(fix, error)
        }
        handler.postDelayed(timeout, 12_000L)
        providers.forEachIndexed { index, provider ->
            if (!finished) try {
                LocationManagerCompat.getCurrentLocation(locationManager, provider, signals[index],
                    ContextCompat.getMainExecutor(context)) { location ->
                    if (!finished) {
                        val ageMs = location?.let { (SystemClock.elapsedRealtimeNanos() - it.elapsedRealtimeNanos) / 1_000_000L }
                        if (location != null && location.hasAccuracy() && ageMs != null &&
                            PickupLocationPolicy.usable(location.latitude, location.longitude, location.accuracy, ageMs)) {
                            finish(PickupFix(RidePoint(location.latitude, location.longitude), location.accuracy), null)
                        } else if (--remaining == 0) {
                            finish(null, "暂时无法获取有效位置，请重试或手动选择上车点")
                        }
                    }
                }
            } catch (_: SecurityException) {
                finish(null, "定位权限已关闭，请允许定位或手动选择上车点")
            } catch (_: Exception) {
                if (--remaining == 0) finish(null, "定位服务暂不可用，请手动选择上车点")
            }
        }
        return {
            finished = true
            handler.removeCallbacks(timeout)
            signals.forEach { it.cancel() }
        }
    }
}
