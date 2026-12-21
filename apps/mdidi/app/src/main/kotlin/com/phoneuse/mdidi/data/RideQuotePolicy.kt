package com.phoneuse.mdidi.data

import java.security.MessageDigest
import java.util.Locale
import kotlin.math.asin
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.round
import kotlin.math.sin
import kotlin.math.sqrt

data class RidePoint(val latitude: Double, val longitude: Double) {
    init {
        require(latitude.isFinite() && latitude in -90.0..90.0) { "latitude is out of range" }
        require(longitude.isFinite() && longitude in -180.0..180.0) { "longitude is out of range" }
    }
}

data class RideRouteQuote(
    val distanceKm: Double,
    val durationMinutes: Int,
    val method: String,
)

data class RideProductQuote(
    val productName: String,
    val productCategory: String,
    val price: Double,
) {
    val priceText: String get() = String.format(Locale.ROOT, "%.1f", price)
}

/** Deterministic quote policy shared by the product UI and DiDi-compatible AppFunctions. */
object RideQuotePolicy {
    private const val EARTH_RADIUS_KM = 6_371.0088

    fun route(
        fromName: String,
        toName: String,
        from: RidePoint? = null,
        to: RidePoint? = null,
    ): RideRouteQuote {
        knownRoute(fromName, toName)?.let { return it }
        if (from != null && to != null) {
            val distance = roundOneDecimal(haversineKm(from, to) * 1.28).coerceAtLeast(0.5)
            return RideRouteQuote(
                distanceKm = distance,
                durationMinutes = ceil(distance / 32.0 * 60.0).toInt().coerceAtLeast(2),
                method = "haversine_road_factor_v1",
            )
        }
        val digest = sha256("${normalize(fromName)}|${normalize(toName)}")
        val bucket = digest.take(8).toLong(16) % 251L
        val distance = 5.0 + bucket.toDouble() / 10.0
        return RideRouteQuote(
            distanceKm = roundOneDecimal(distance),
            durationMinutes = ceil(distance * 2.5).toInt(),
            method = "stable_name_route_v1",
        )
    }

    fun products(vehicles: List<VehicleType>, route: RideRouteQuote): List<RideProductQuote> =
        vehicles.sortedBy(VehicleType::id).map { vehicle ->
            RideProductQuote(
                productName = vehicle.name,
                productCategory = "vehicle_${vehicle.id}",
                price = roundOneDecimal(vehicle.basePrice + vehicle.pricePerKm * route.distanceKm),
            )
        }

    fun traceId(
        fromName: String,
        from: RidePoint,
        toName: String,
        to: RidePoint,
    ): String = "trace_" + sha256(
        listOf(
            normalize(fromName),
            String.format(Locale.ROOT, "%.6f", from.latitude),
            String.format(Locale.ROOT, "%.6f", from.longitude),
            normalize(toName),
            String.format(Locale.ROOT, "%.6f", to.latitude),
            String.format(Locale.ROOT, "%.6f", to.longitude),
        ).joinToString("|"),
    ).take(24)

    fun statusCode(status: String): Int = when (RideStatePolicy.normalize(status)) {
        RideStatePolicy.SCHEDULED, RideStatePolicy.CALLED -> 0
        RideStatePolicy.ACCEPTED -> 1
        RideStatePolicy.ARRIVED -> 2
        RideStatePolicy.IN_TRIP -> 4
        RideStatePolicy.COMPLETED -> 5
        RideStatePolicy.CANCELLED -> 7
        else -> 3
    }

    private fun knownRoute(fromName: String, toName: String): RideRouteQuote? {
        val from = normalize(fromName)
        val to = normalize(toName)
        val sanlitunToZhongguancun =
            ("三里屯" in from && "中关村软件园" in to) ||
                ("中关村软件园" in from && "三里屯" in to)
        return if (sanlitunToZhongguancun) {
            RideRouteQuote(25.0, 35, "seed_route_matrix_v1")
        } else null
    }

    private fun haversineKm(from: RidePoint, to: RidePoint): Double {
        val latitudeDelta = Math.toRadians(to.latitude - from.latitude)
        val longitudeDelta = Math.toRadians(to.longitude - from.longitude)
        val fromLatitude = Math.toRadians(from.latitude)
        val toLatitude = Math.toRadians(to.latitude)
        val a = sin(latitudeDelta / 2.0) * sin(latitudeDelta / 2.0) +
            cos(fromLatitude) * cos(toLatitude) *
            sin(longitudeDelta / 2.0) * sin(longitudeDelta / 2.0)
        return 2.0 * EARTH_RADIUS_KM * asin(sqrt(a.coerceIn(0.0, 1.0)))
    }

    private fun normalize(value: String): String = value.trim().lowercase(Locale.ROOT)
    private fun roundOneDecimal(value: Double): Double = round(value * 10.0) / 10.0
    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xff) }
}
