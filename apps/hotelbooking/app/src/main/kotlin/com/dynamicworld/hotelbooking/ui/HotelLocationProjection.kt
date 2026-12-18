package com.dynamicworld.hotelbooking.ui

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

private data class HotelMarketCity(
    val name: String,
    val latitude: Double,
    val longitude: Double,
)

/**
 * Projects an Android framework location into a customer-facing destination
 * only when DynamicWorld actually has inventory in that market. Unknown
 * coordinates deliberately return an empty value: raw latitude/longitude is
 * debug data, and presenting all hotels as "nearby" would be false product UI.
 */
internal fun nearestHotelInventoryCity(latitude: Double, longitude: Double): String {
    val cities = listOf(
        HotelMarketCity("Shanghai", 31.2304, 121.4737),
        HotelMarketCity("Chengdu", 30.5728, 104.0668),
        HotelMarketCity("San Francisco", 37.7749, -122.4194),
        HotelMarketCity("Los Angeles", 34.0522, -118.2437),
        HotelMarketCity("Denver", 39.7392, -104.9903),
    )
    val nearest = cities.minByOrNull {
        distanceKm(latitude, longitude, it.latitude, it.longitude)
    } ?: return ""
    return nearest.name.takeIf {
        distanceKm(latitude, longitude, nearest.latitude, nearest.longitude) <= 150.0
    }.orEmpty()
}

private fun distanceKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
    val radiusKm = 6_371.0
    val dLat = Math.toRadians(lat2 - lat1)
    val dLon = Math.toRadians(lon2 - lon1)
    val a = sin(dLat / 2) * sin(dLat / 2) +
        cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
        sin(dLon / 2) * sin(dLon / 2)
    return radiusKm * 2 * atan2(sqrt(a), sqrt(1 - a))
}
