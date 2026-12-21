package com.phoneuse.mdidi.data

import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

data class ResolvedRideLocation(
    val name: String,
    val address: String,
    val point: RidePoint,
    val canonicalLocationId: Int?,
)

/** Resolve imported coordinates against the same product-owned location catalog. */
object RideLocationResolver {
    private const val MAX_MATCH_DISTANCE_KM = 1.0
    private const val EARTH_RADIUS_KM = 6_371.0088

    fun resolve(point: RidePoint, locations: List<Location>): ResolvedRideLocation {
        val match = locations.asSequence()
            .filter { it.latitude != null && it.longitude != null }
            .map { location ->
                location to distanceKm(
                    point,
                    RidePoint(requireNotNull(location.latitude), requireNotNull(location.longitude)),
                )
            }
            .minByOrNull { it.second }
            ?.takeIf { it.second <= MAX_MATCH_DISTANCE_KM }
            ?.first
        return if (match != null) {
            ResolvedRideLocation(match.name, match.address, point, match.id)
        } else {
            ResolvedRideLocation("地图选点", "${point.longitude},${point.latitude}", point, null)
        }
    }

    private fun distanceKm(from: RidePoint, to: RidePoint): Double {
        val latitudeDelta = Math.toRadians(to.latitude - from.latitude)
        val longitudeDelta = Math.toRadians(to.longitude - from.longitude)
        val fromLatitude = Math.toRadians(from.latitude)
        val toLatitude = Math.toRadians(to.latitude)
        val a = sin(latitudeDelta / 2.0) * sin(latitudeDelta / 2.0) +
            cos(fromLatitude) * cos(toLatitude) *
            sin(longitudeDelta / 2.0) * sin(longitudeDelta / 2.0)
        return 2.0 * EARTH_RADIUS_KM * asin(sqrt(a.coerceIn(0.0, 1.0)))
    }
}
