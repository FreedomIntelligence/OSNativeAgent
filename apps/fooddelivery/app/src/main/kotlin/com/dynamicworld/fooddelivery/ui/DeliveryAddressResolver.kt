package com.dynamicworld.fooddelivery.ui

import android.content.Context
import android.location.Address
import android.location.Geocoder
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import kotlin.coroutines.resume

/** A GPS fix is not a street address. Only Android's geocoder may supply one. */
internal suspend fun resolveDeliveryAddress(context: Context, latitude: Double, longitude: Double): String? {
    if (!Geocoder.isPresent()) return null
    val geocoder = Geocoder(context, Locale.getDefault())
    val addresses = withTimeoutOrNull(10_000L) {
        if (Build.VERSION.SDK_INT >= 33) {
            suspendCancellableCoroutine<List<Address>> { continuation ->
                try {
                    geocoder.getFromLocation(latitude, longitude, 1, object : Geocoder.GeocodeListener {
                        override fun onGeocode(addresses: MutableList<Address>) {
                            if (continuation.isActive) continuation.resume(addresses)
                        }
                        override fun onError(errorMessage: String?) {
                            if (continuation.isActive) continuation.resume(emptyList())
                        }
                    })
                } catch (_: Exception) {
                    if (continuation.isActive) continuation.resume(emptyList())
                }
            }
        } else {
            withContext(Dispatchers.IO) {
                @Suppress("DEPRECATION")
                val result = runCatching { geocoder.getFromLocation(latitude, longitude, 1) }.getOrNull()
                result.orEmpty()
            }
        }
    }.orEmpty()
    // A city/country-only result cannot serve as a courier delivery address.
    return addresses.firstOrNull()?.takeIf { !it.thoroughfare.isNullOrBlank() }
        ?.getAddressLine(0)?.trim()?.takeIf { it.isNotBlank() }
}
