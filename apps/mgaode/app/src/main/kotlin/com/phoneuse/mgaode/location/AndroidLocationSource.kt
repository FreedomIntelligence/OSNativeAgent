package com.phoneuse.mgaode.location

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import androidx.core.content.ContextCompat
import com.phoneuse.mgaode.data.GeoPoint
import com.phoneuse.mgaode.data.LocationFallbackReason
import com.phoneuse.mgaode.data.LocationOrigin
import com.phoneuse.mgaode.data.MapLocation
import com.phoneuse.mgaode.data.SeedLocation

/** Foreground framework location source with an explicit, labelled seed fallback. */
class AndroidLocationSource(context: Context) {
    private val appContext = context.applicationContext
    private val manager = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager

    fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    fun currentOrFallback(): MapLocation {
        if (!hasLocationPermission()) return SeedLocation.fallback(LocationFallbackReason.PERMISSION_REQUIRED)
        val providers = permittedEnabledProviders()
        if (providers.isEmpty()) return SeedLocation.fallback(LocationFallbackReason.PROVIDER_DISABLED)
        return runCatching { bestLastKnown(providers)?.toMapLocation() }
            .getOrNull()
            ?: SeedLocation.fallback(LocationFallbackReason.NO_FIX)
    }

    /**
     * Emits the best current reading immediately and then foreground provider
     * updates. The returned function must be called when the UI leaves composition.
     */
    @SuppressLint("MissingPermission")
    fun observe(onLocation: (MapLocation) -> Unit): () -> Unit {
        val initial = currentOrFallback()
        onLocation(initial)
        if (!hasLocationPermission()) return {}
        val locationManager = manager ?: return {}
        val providers = permittedEnabledProviders()
        if (providers.isEmpty()) return {}

        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) = onLocation(location.toMapLocation())

            @Deprecated("Deprecated in Android")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit

            override fun onProviderEnabled(provider: String) = Unit

            override fun onProviderDisabled(provider: String) {
                if (permittedEnabledProviders().isEmpty()) {
                    onLocation(SeedLocation.fallback(LocationFallbackReason.PROVIDER_DISABLED))
                }
            }
        }

        val registered = runCatching {
            providers.forEach { provider ->
                locationManager.requestLocationUpdates(
                    provider,
                    MIN_UPDATE_MILLIS,
                    MIN_UPDATE_METERS,
                    listener,
                    Looper.getMainLooper(),
                )
            }
            true
        }.getOrElse {
            onLocation(SeedLocation.fallback(LocationFallbackReason.FRAMEWORK_ERROR))
            false
        }
        return {
            if (registered) runCatching { locationManager.removeUpdates(listener) }
        }
    }

    @SuppressLint("MissingPermission")
    private fun bestLastKnown(providers: List<String>): Location? = manager?.let { locationManager ->
        providers.mapNotNull { provider ->
            runCatching { locationManager.getLastKnownLocation(provider) }.getOrNull()
        }.sortedWith(compareByDescending<Location> { it.time }.thenBy { it.accuracy })
            .firstOrNull()
    }

    private fun permittedEnabledProviders(): List<String> {
        val locationManager = manager ?: return emptyList()
        val fine = ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        return buildList {
            if (fine && runCatching { locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER) }.getOrDefault(false)) {
                add(LocationManager.GPS_PROVIDER)
            }
            if (runCatching { locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER) }.getOrDefault(false)) {
                add(LocationManager.NETWORK_PROVIDER)
            }
            if (isEmpty() && runCatching { locationManager.isProviderEnabled(LocationManager.PASSIVE_PROVIDER) }.getOrDefault(false)) {
                add(LocationManager.PASSIVE_PROVIDER)
            }
        }
    }

    private fun Location.toMapLocation(): MapLocation = MapLocation(
        point = GeoPoint(latitude, longitude),
        origin = LocationOrigin.FRAMEWORK,
        accuracyMeters = accuracy.toDouble(),
        provider = provider,
        observedAtMillis = time,
    )

    private companion object {
        const val MIN_UPDATE_MILLIS = 1_000L
        const val MIN_UPDATE_METERS = 5f
    }
}
