package com.phoneuse.mgaode.data

import java.util.Locale
import kotlin.math.asin
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

data class GeoPoint(
    val latitude: Double,
    val longitude: Double,
) {
    init {
        require(latitude.isFinite() && latitude in -90.0..90.0) { "latitude is out of range" }
        require(longitude.isFinite() && longitude in -180.0..180.0) { "longitude is out of range" }
    }
}

enum class LocationOrigin {
    FRAMEWORK,
    GEO_DEEP_LINK,
    SEED_FALLBACK,
}

enum class LocationFallbackReason {
    PERMISSION_REQUIRED,
    PROVIDER_DISABLED,
    NO_FIX,
    FRAMEWORK_ERROR,
}

data class MapLocation(
    val point: GeoPoint,
    val origin: LocationOrigin,
    val accuracyMeters: Double? = null,
    val provider: String? = null,
    val observedAtMillis: Long? = null,
    val fallbackReason: LocationFallbackReason? = null,
)

object SeedLocation {
    // The bundled POI market is centered in Beijing. Keeping this fallback explicit
    // makes no-permission/no-fix behavior deterministic without pretending it is a
    // framework observation.
    val BEIJING_CENTER = GeoPoint(latitude = 39.9042, longitude = 116.4074)

    fun fallback(reason: LocationFallbackReason): MapLocation = MapLocation(
        point = BEIJING_CENTER,
        origin = LocationOrigin.SEED_FALLBACK,
        fallbackReason = reason,
    )
}

data class RankedPlace(
    val poi: POI,
    val distanceMeters: Double,
)

data class RouteEstimate(
    val mode: String,
    val straightLineMeters: Double,
    val estimatedDistanceMeters: Double,
    val estimatedDurationMinutes: Int,
    val method: String,
    val seedRouteId: Int? = null,
    val resolvedOriginName: String? = null,
    val resolvedDestinationName: String? = null,
)

/** Android-free place and route policy shared by GUI and AppFunctions. */
object MapQueryPolicy {
    fun parseSearchRadius(value: String?): Double {
        val text = value?.trim().orEmpty()
        val radius = if (text.isEmpty()) 5_000.0 else text.toDoubleOrNull()
            ?: throw IllegalArgumentException("max_distance must be a number in meters")
        require(radius.isFinite() && radius in 1.0..200_000.0) { "max_distance is invalid" }
        return radius
    }

    private const val EARTH_RADIUS_METERS = 6_371_008.8

    fun haversineMeters(from: GeoPoint, to: GeoPoint): Double {
        val latitudeDelta = Math.toRadians(to.latitude - from.latitude)
        val longitudeDelta = Math.toRadians(to.longitude - from.longitude)
        val fromLatitude = Math.toRadians(from.latitude)
        val toLatitude = Math.toRadians(to.latitude)
        val a = sin(latitudeDelta / 2.0) * sin(latitudeDelta / 2.0) +
            cos(fromLatitude) * cos(toLatitude) *
            sin(longitudeDelta / 2.0) * sin(longitudeDelta / 2.0)
        return 2.0 * EARTH_RADIUS_METERS * asin(sqrt(a.coerceIn(0.0, 1.0)))
    }

    fun rankByDistance(pois: List<POI>, origin: GeoPoint): List<RankedPlace> =
        pois.map { poi ->
            RankedPlace(
                poi = poi,
                distanceMeters = haversineMeters(origin, GeoPoint(poi.latitude, poi.longitude)),
            )
        }.sortedWith(compareBy<RankedPlace> { it.distanceMeters }.thenBy { it.poi.id })

    fun nearby(
        pois: List<POI>,
        origin: GeoPoint,
        query: String = "",
        category: String = "",
        radiusMeters: Double? = null,
        limit: Int = 30,
    ): List<RankedPlace> {
        require(limit in 1..100) { "limit is out of range" }
        if (radiusMeters != null) require(radiusMeters.isFinite() && radiusMeters in 1.0..200_000.0) {
            "radiusMeters is out of range"
        }
        val normalizedQuery = normalize(query)
        val normalizedCategory = normalize(category)
        return rankByDistance(
            pois.filter { poi ->
                (normalizedQuery.isEmpty() || searchableText(poi).contains(normalizedQuery)) &&
                    (normalizedCategory.isEmpty() || normalize(poi.category) == normalizedCategory ||
                        normalize(poi.subCategory).contains(normalizedCategory) ||
                        poi.tags.any { normalize(it).contains(normalizedCategory) })
            },
            origin,
        ).asSequence()
            .filter { radiusMeters == null || it.distanceMeters <= radiusMeters }
            .take(limit)
            .toList()
    }

    fun resolvePlace(
        pois: List<POI>,
        query: String,
        origin: GeoPoint? = null,
        limit: Int = 10,
    ): List<RankedPlace> {
        require(limit in 1..50) { "limit is out of range" }
        val normalizedQuery = normalize(query)
        require(normalizedQuery.isNotEmpty()) { "query is required" }
        return pois.asSequence()
            .mapNotNull { poi ->
                semanticRank(poi, normalizedQuery)?.let { rank ->
                    val meters = distance(origin, poi)
                    SemanticCandidate(poi, rank, meters, if (meters < 0.0) Double.POSITIVE_INFINITY else meters)
                }
            }
            .sortedWith(
                compareBy<SemanticCandidate> { it.rank }
                    .thenBy { it.sortDistanceMeters }
                    .thenBy { it.poi.id },
            )
            .take(limit)
            .map { RankedPlace(it.poi, it.distanceMeters) }
            .toList()
    }

    /** Exact bilingual aliases for cities actually present in the frozen seed. */
    fun cityMatches(actual: String, requested: String): Boolean =
        canonicalCity(actual) == canonicalCity(requested)

    fun estimateRoute(
        from: GeoPoint,
        to: GeoPoint,
        requestedMode: String,
        pois: List<POI> = emptyList(),
        routes: List<RouteSet> = emptyList(),
        poiMatchRadiusMeters: Double = 500.0,
    ): RouteEstimate {
        require(poiMatchRadiusMeters.isFinite() && poiMatchRadiusMeters > 0.0) {
            "poiMatchRadiusMeters is out of range"
        }
        val mode = normalizeMode(requestedMode)
        val straight = haversineMeters(from, to)
        seedRouteEstimate(from, to, mode, straight, pois, routes, poiMatchRadiusMeters)?.let {
            return it
        }
        val (distanceFactor, speedMetersPerSecond) = when (mode) {
            "walking" -> 1.15 to 1.35
            "cycling" -> 1.20 to 4.20
            "transit" -> 1.35 to 7.50
            else -> 1.28 to 9.50
        }
        val estimatedDistance = straight * distanceFactor
        return RouteEstimate(
            mode = mode,
            straightLineMeters = straight,
            estimatedDistanceMeters = estimatedDistance,
            estimatedDurationMinutes = ceil(estimatedDistance / speedMetersPerSecond / 60.0)
                .toInt()
                .coerceAtLeast(1),
            method = ROUTE_METHOD_HEURISTIC,
        )
    }

    fun formatDistance(distanceMeters: Double): String {
        val safeMeters = distanceMeters.coerceAtLeast(0.0)
        return when {
            safeMeters < 1_000.0 -> "${safeMeters.roundToInt()}米"
            safeMeters < 10_000.0 -> String.format(Locale.ROOT, "%.1f公里", safeMeters / 1_000.0)
            else -> "${(safeMeters / 1_000.0).roundToInt()}公里"
        }
    }

    private fun distance(origin: GeoPoint?, poi: POI): Double = origin?.let {
        haversineMeters(it, GeoPoint(poi.latitude, poi.longitude))
    } ?: -1.0

    private fun seedRouteEstimate(
        from: GeoPoint,
        to: GeoPoint,
        mode: String,
        straightLineMeters: Double,
        pois: List<POI>,
        routes: List<RouteSet>,
        poiMatchRadiusMeters: Double,
    ): RouteEstimate? {
        val origins = nearbyPois(pois, from, poiMatchRadiusMeters)
        val destinations = nearbyPois(pois, to, poiMatchRadiusMeters)
        var best: SeedRouteMatch? = null
        for ((origin, originDistance) in origins) {
            for ((destination, destinationDistance) in destinations) {
                for (route in routes) {
                    if (!routeNamesMatch(route, origin.name, destination.name) &&
                        !routeNamesMatch(route, destination.name, origin.name)
                    ) continue
                    val option = route.options.firstOrNull { normalizeMode(it.mode) == mode } ?: continue
                    val durationMinutes = RouteTrafficPolicy.parseDurationMinutes(option.duration) ?: continue
                    val distanceMeters = parseDistanceMeters(option.distance) ?: continue
                    val candidate = SeedRouteMatch(
                        routeId = route.id,
                        coordinateErrorMeters = originDistance + destinationDistance,
                        durationMinutes = durationMinutes,
                        distanceMeters = distanceMeters,
                        originName = origin.name,
                        destinationName = destination.name,
                    )
                    val current = best
                    if (current == null ||
                        candidate.coordinateErrorMeters < current.coordinateErrorMeters ||
                        (candidate.coordinateErrorMeters == current.coordinateErrorMeters &&
                            candidate.routeId < current.routeId)
                    ) best = candidate
                }
            }
        }
        val match = best ?: return null
        return RouteEstimate(
            mode = mode,
            straightLineMeters = straightLineMeters,
            estimatedDistanceMeters = match.distanceMeters,
            estimatedDurationMinutes = match.durationMinutes,
            method = ROUTE_METHOD_SEED_MATRIX,
            seedRouteId = match.routeId,
            resolvedOriginName = match.originName,
            resolvedDestinationName = match.destinationName,
        )
    }

    private fun nearbyPois(pois: List<POI>, point: GeoPoint, radiusMeters: Double): List<Pair<POI, Double>> =
        pois.asSequence()
            .map { it to haversineMeters(point, GeoPoint(it.latitude, it.longitude)) }
            .filter { (_, meters) -> meters <= radiusMeters }
            .sortedWith(compareBy<Pair<POI, Double>> { it.second }.thenBy { it.first.id })
            .toList()

    private fun routeNamesMatch(route: RouteSet, originName: String, destinationName: String): Boolean =
        normalize(route.startName) == normalize(originName) &&
            normalize(route.endName) == normalize(destinationName)

    private fun parseDistanceMeters(raw: String): Double? {
        val match = DISTANCE.matchEntire(raw.trim().lowercase(Locale.ROOT)) ?: return null
        val value = match.groupValues[1].toDoubleOrNull() ?: return null
        return when (match.groupValues[2]) {
            "公里", "千米", "km" -> value * 1_000.0
            else -> value
        }
    }

    private fun semanticRank(poi: POI, query: String): Int? {
        val name = normalize(poi.name)
        return when {
            name == query -> 0
            poi.tags.any { normalize(it) == query } -> 1
            name.startsWith(query) -> 2
            name.contains(query) -> 3
            normalize(poi.category) == query || normalize(poi.subCategory).contains(query) -> 4
            searchableText(poi).contains(query) -> 5
            else -> null
        }
    }

    private fun searchableText(poi: POI): String = listOf(
        poi.name,
        poi.category,
        poi.subCategory,
        poi.address,
        poi.city,
        poi.district,
        poi.tags.joinToString(" "),
    ).joinToString(" ") { normalize(it) }

    private fun normalize(value: String): String = value.trim().lowercase(Locale.ROOT)

    private fun canonicalCity(value: String): String {
        val normalized = normalize(value)
            .removeSuffix("市")
            .replace(Regex("[\\s._-]+"), "")
        return CITY_ALIASES[normalized] ?: normalized
    }

    private fun normalizeMode(value: String): String = when (normalize(value)) {
        "walk", "walking", "步行" -> "walking"
        "bike", "bicycle", "cycling", "骑行" -> "cycling"
        "bus", "subway", "transit", "公共交通", "公交", "地铁" -> "transit"
        "taxi", "打车", "出租车" -> "taxi"
        else -> "driving"
    }

    private data class SemanticCandidate(
        val poi: POI,
        val rank: Int,
        val distanceMeters: Double,
        val sortDistanceMeters: Double,
    )

    private data class SeedRouteMatch(
        val routeId: Int,
        val coordinateErrorMeters: Double,
        val durationMinutes: Int,
        val distanceMeters: Double,
        val originName: String,
        val destinationName: String,
    )

    private val DISTANCE = Regex("^(\\d+(?:\\.\\d+)?)\\s*(公里|千米|km|米|m)$")
    private val CITY_ALIASES = mapOf(
        "shanghai" to "上海",
        "beijing" to "北京",
        "nanjing" to "南京",
        "guangzhou" to "广州",
        "chengdu" to "成都",
        "hangzhou" to "杭州",
        "guiyang" to "贵阳",
    )
    const val ROUTE_METHOD_SEED_MATRIX = "seed_route_matrix_v1"
    const val ROUTE_METHOD_HEURISTIC = "haversine_mode_speed_v1"
}
