package com.dynamicworld.systemstate

import android.Manifest
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

enum class LocationPermissionState {
    FINE,
    COARSE,
    DENIED;

    val granted: Boolean
        get() = this != DENIED
}

data class DeviceLocation(
    val latitude: Double,
    val longitude: Double,
    val accuracyMeters: Float?,
    val provider: String,
    val observedAt: Long,
) {
    fun coordinateLabel(): String = String.format(Locale.US, "%.5f, %.5f", latitude, longitude)
}

data class AndroidSystemState(
    val networkAvailable: Boolean = false,
    val networkValidated: Boolean = false,
    val networkTransports: Set<String> = emptySet(),
    val airplaneMode: Boolean = false,
    val wifiEnabled: Boolean = false,
    val locationEnabled: Boolean = false,
    val locationPermission: LocationPermissionState = LocationPermissionState.DENIED,
    val location: DeviceLocation? = null,
    val batteryLevel: Int = -1,
    val batteryCharging: Boolean = false,
    val interruptionFilter: Int = NotificationManager.INTERRUPTION_FILTER_UNKNOWN,
) {
    val locationAvailable: Boolean
        get() = locationEnabled && locationPermission.granted && location != null

    val focusActive: Boolean
        get() = interruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL &&
            interruptionFilter != NotificationManager.INTERRUPTION_FILTER_UNKNOWN

    val focusProfile: String
        get() = when (interruptionFilter) {
            NotificationManager.INTERRUPTION_FILTER_ALL -> "all"
            NotificationManager.INTERRUPTION_FILTER_PRIORITY -> "priority"
            NotificationManager.INTERRUPTION_FILTER_NONE -> "none"
            NotificationManager.INTERRUPTION_FILTER_ALARMS -> "alarms"
            else -> "unknown"
        }

    fun locationLabel(): String = location?.coordinateLabel() ?: "Location unavailable"
}

/** Reads a point-in-time snapshot from Android framework services only. */
object AndroidSystemStateProbe {
    fun read(context: Context, preferredLocation: DeviceLocation? = null): AndroidSystemState {
        val app = context.applicationContext
        val connectivity = app.getSystemService(ConnectivityManager::class.java)
        val activeNetwork = connectivity?.activeNetwork
        val capabilities = activeNetwork?.let(connectivity::getNetworkCapabilities)
        val hasInternet = capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        val suspended = capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED) == false
        val transports = buildSet {
            if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) add("wifi")
            if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true) add("cellular")
            if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true) add("ethernet")
            if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) add("vpn")
            if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) == true) add("bluetooth")
        }

        val wifi = app.getSystemService(WifiManager::class.java)
        val locationManager = app.getSystemService(LocationManager::class.java)
        val permission = locationPermission(app)
        val lastLocation = preferredLocation ?: readLastKnownLocation(locationManager, permission)

        val batteryIntent = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val batteryManager = app.getSystemService(BatteryManager::class.java)
        val rawLevel = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val levelFromBroadcast = if (rawLevel >= 0 && scale > 0) rawLevel * 100 / scale else -1
        val levelFromManager = batteryManager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
            ?: BatteryManager.BATTERY_STATUS_UNKNOWN
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL

        val notifications = app.getSystemService(NotificationManager::class.java)
        return AndroidSystemState(
            networkAvailable = activeNetwork != null && hasInternet && !suspended,
            networkValidated = capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true,
            networkTransports = transports,
            airplaneMode = Settings.Global.getInt(
                app.contentResolver,
                Settings.Global.AIRPLANE_MODE_ON,
                0,
            ) == 1,
            wifiEnabled = wifi?.isWifiEnabled == true,
            locationEnabled = isLocationEnabled(app, locationManager),
            locationPermission = permission,
            location = lastLocation,
            batteryLevel = if (levelFromBroadcast >= 0) levelFromBroadcast else levelFromManager,
            batteryCharging = charging,
            interruptionFilter = notifications?.currentInterruptionFilter
                ?: NotificationManager.INTERRUPTION_FILTER_UNKNOWN,
        )
    }

    fun networkAvailable(context: Context): Boolean = read(context).networkAvailable

    fun locationPermission(context: Context): LocationPermissionState = when {
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED -> LocationPermissionState.FINE
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED -> LocationPermissionState.COARSE
        else -> LocationPermissionState.DENIED
    }

    private fun readLastKnownLocation(
        locationManager: LocationManager?,
        permission: LocationPermissionState,
    ): DeviceLocation? {
        if (locationManager == null || !permission.granted) return null
        return try {
            locationManager.getProviders(true)
                .mapNotNull { provider ->
                    @Suppress("MissingPermission")
                    locationManager.getLastKnownLocation(provider)
                }
                .maxByOrNull(Location::getTime)
                ?.toDeviceLocation()
        } catch (_: SecurityException) {
            null
        }
    }
}

/**
 * Lifecycle-bound live system-state reader. Call [start] once when the owner is
 * active and [close] from the owner's teardown (for example ViewModel.onCleared).
 */
class AndroidSystemStateReader(context: Context) : AutoCloseable {
    private val app = context.applicationContext
    private val connectivity = app.getSystemService(ConnectivityManager::class.java)
    private val locationManager = app.getSystemService(LocationManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val started = AtomicBoolean(false)
    private val _state = MutableStateFlow(AndroidSystemStateProbe.read(app))
    val state: StateFlow<AndroidSystemState> = _state.asStateFlow()

    @Volatile
    private var latestLocation: DeviceLocation? = _state.value.location

    @Volatile
    private var latestPermission: LocationPermissionState = _state.value.locationPermission

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = refresh()
        override fun onLost(network: Network) = refresh()
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = refresh()
    }

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val reconfigureLocation = intent?.action == LocationManager.PROVIDERS_CHANGED_ACTION
            refresh(reconfigureLocation = reconfigureLocation)
            // Airplane/Wi-Fi broadcasts can arrive before ConnectivityService
            // has removed or validated the default network. Re-read after the
            // framework transition settles so Apps cannot remain on a stale
            // online snapshot when a callback races startup.
            mainHandler.postDelayed({
                if (started.get()) refresh(reconfigureLocation = reconfigureLocation)
            }, 750L)
        }
    }

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            latestLocation = location.toDeviceLocation()
            refresh()
        }

        override fun onProviderEnabled(provider: String) = refresh(reconfigureLocation = true)
        override fun onProviderDisabled(provider: String) = refresh(reconfigureLocation = true)
        @Deprecated("Deprecated in Android")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
    }

    fun start(): AndroidSystemStateReader {
        if (!started.compareAndSet(false, true)) return this
        try {
            connectivity?.registerDefaultNetworkCallback(networkCallback)
        } catch (_: RuntimeException) {
            // Snapshot reads remain available even if callback registration fails.
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_AIRPLANE_MODE_CHANGED)
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            @Suppress("DEPRECATION")
            addAction(ConnectivityManager.CONNECTIVITY_ACTION)
            addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
            addAction(LocationManager.PROVIDERS_CHANGED_ACTION)
            addAction(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED)
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(stateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                app.registerReceiver(stateReceiver, filter)
            }
        } catch (_: RuntimeException) {
            // A missing callback must not turn real snapshot reads into fake defaults.
        }
        configureLocationUpdates()
        refresh()
        return this
    }

    fun refreshPermissionState() {
        refresh(reconfigureLocation = true)
    }

    fun refresh(reconfigureLocation: Boolean = false) {
        if (reconfigureLocation && started.get()) configureLocationUpdates()
        val permission = AndroidSystemStateProbe.locationPermission(app)
        if (permission != latestPermission) {
            // Never retain a precise fix across a runtime permission downgrade.
            latestLocation = null
            latestPermission = permission
        }
        val snapshot = AndroidSystemStateProbe.read(app, latestLocation)
        if (!snapshot.locationPermission.granted || !snapshot.locationEnabled) {
            latestLocation = null
            _state.value = snapshot.copy(location = null)
        } else {
            _state.value = snapshot
        }
    }

    private fun configureLocationUpdates() {
        mainHandler.post {
            try {
                locationManager?.removeUpdates(locationListener)
            } catch (_: RuntimeException) {
                // No active registration.
            }
            val permission = AndroidSystemStateProbe.locationPermission(app)
            if (!started.get() || !permission.granted || !isLocationEnabled(app, locationManager)) return@post
            val providers = locationManager.getProviders(true)
            providers.forEach { provider ->
                try {
                    @Suppress("MissingPermission")
                    locationManager.requestLocationUpdates(
                        provider,
                        1_000L,
                        0f,
                        locationListener,
                        Looper.getMainLooper(),
                    )
                } catch (_: SecurityException) {
                    return@forEach
                } catch (_: IllegalArgumentException) {
                    return@forEach
                }
            }
        }
    }

    override fun close() {
        if (!started.compareAndSet(true, false)) return
        try {
            connectivity?.unregisterNetworkCallback(networkCallback)
        } catch (_: RuntimeException) {
            // Already unregistered or never registered.
        }
        try {
            app.unregisterReceiver(stateReceiver)
        } catch (_: RuntimeException) {
            // Already unregistered or registration failed.
        }
        mainHandler.post {
            try {
                locationManager?.removeUpdates(locationListener)
            } catch (_: RuntimeException) {
                // Already unregistered.
            }
        }
    }
}

private fun Location.toDeviceLocation(): DeviceLocation = DeviceLocation(
    latitude = latitude,
    longitude = longitude,
    accuracyMeters = accuracy.takeIf { hasAccuracy() },
    provider = provider ?: "unknown",
    observedAt = time,
)

private fun isLocationEnabled(context: Context, locationManager: LocationManager?): Boolean {
    if (locationManager == null) return false
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        locationManager.isLocationEnabled
    } else {
        @Suppress("DEPRECATION")
        Settings.Secure.getInt(
            context.contentResolver,
            Settings.Secure.LOCATION_MODE,
            Settings.Secure.LOCATION_MODE_OFF,
        ) != Settings.Secure.LOCATION_MODE_OFF
    }
}
