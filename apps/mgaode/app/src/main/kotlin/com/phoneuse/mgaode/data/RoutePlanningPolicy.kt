package com.phoneuse.mgaode.data

/** A UI-ready route produced by the same coordinate policy used by AppFunctions. */
data class LocationRoutePlan(
    val route: RouteSet,
    val method: String,
    val sourceText: String,
)

/** Android-free policy for turning a device location into a route-planning result. */
object RoutePlanningPolicy {
    fun fromNamedPlaces(
        start: String,
        end: String,
        requestedMode: String,
        pois: List<POI>,
        routes: List<RouteSet>,
    ): LocationRoutePlan? {
        if (start.isBlank() || end.isBlank()) return null
        val origin = MapQueryPolicy.resolvePlace(pois, start, limit = 1).firstOrNull()?.poi ?: return null
        val destination = MapQueryPolicy.resolvePlace(pois, end, limit = 1).firstOrNull()?.poi ?: return null
        val estimate = MapQueryPolicy.estimateRoute(
            from = GeoPoint(origin.latitude, origin.longitude),
            to = GeoPoint(destination.latitude, destination.longitude),
            requestedMode = requestedMode,
            pois = pois,
            routes = routes,
        )
        val seedRoute = estimate.seedRouteId?.let { id -> routes.firstOrNull { it.id == id } }
        return LocationRoutePlan(
            route = seedRoute?.copy(startName = origin.name, endName = destination.name)
                ?: heuristicRoute(estimate, destination.name, origin.name),
            method = estimate.method,
            sourceText = if (seedRoute == null) {
                "路线来源：距离估算 · 不含实时路况"
            } else {
                "路线来源：离线路线库 · 不含实时路况"
            },
        )
    }

    fun fromCurrentLocation(
        location: MapLocation,
        destination: GeoPoint,
        destinationLabel: String,
        requestedMode: String,
        pois: List<POI>,
        routes: List<RouteSet>,
    ): LocationRoutePlan {
        val estimate = MapQueryPolicy.estimateRoute(
            from = location.point,
            to = destination,
            requestedMode = requestedMode,
            pois = pois,
            routes = routes,
        )
        val seedRoute = estimate.seedRouteId?.let { routeId -> routes.firstOrNull { it.id == routeId } }
        val route = if (seedRoute != null) {
            seedRoute.copy(
                startName = currentLocationLabel(estimate.resolvedOriginName),
                endName = estimate.resolvedDestinationName ?: destinationLabel,
            )
        } else {
            heuristicRoute(estimate, destinationLabel)
        }
        return LocationRoutePlan(
            route = route,
            method = estimate.method,
            sourceText = sourceText(location, estimate.method),
        )
    }

    private fun currentLocationLabel(resolvedOriginName: String?): String =
        resolvedOriginName?.let { "我的位置（$it）" } ?: "我的位置"

    private fun heuristicRoute(
        estimate: RouteEstimate, destinationLabel: String, originLabel: String = "我的位置",
    ): RouteSet = RouteSet(
        id = syntheticRouteId(estimate, destinationLabel, originLabel),
        startName = originLabel,
        endName = destinationLabel,
        options = listOf(
            RouteOption(
                mode = estimate.mode,
                duration = "${estimate.estimatedDurationMinutes}分钟",
                distance = MapQueryPolicy.formatDistance(estimate.estimatedDistanceMeters),
                cost = "",
                trafficLights = 0,
                description = "距离估算·不含实时路况",
            ),
        ),
    )

    private fun syntheticRouteId(estimate: RouteEstimate, destinationLabel: String, originLabel: String): Int {
        val stable = listOf(
            estimate.mode,
            estimate.straightLineMeters.toBits().toString(),
            destinationLabel,
            originLabel,
        ).joinToString("|").hashCode().toLong() and 0x7fff_ffffL
        return -(stable % 1_000_000_000L).toInt() - 1
    }

    private fun sourceText(location: MapLocation, method: String): String {
        val methodText = if (method == MapQueryPolicy.ROUTE_METHOD_SEED_MATRIX) {
            "已匹配离线路线"
        } else {
            "距离估算"
        }
        val locationText = when (location.origin) {
            LocationOrigin.FRAMEWORK -> "系统定位"
            LocationOrigin.GEO_DEEP_LINK -> "地图链接指定位置"
            LocationOrigin.SEED_FALLBACK -> when (location.fallbackReason) {
                LocationFallbackReason.PERMISSION_REQUIRED -> "默认北京中心 · 未授予定位权限 · 后备估算"
                LocationFallbackReason.PROVIDER_DISABLED -> "默认北京中心 · 系统定位已关闭 · 后备估算"
                LocationFallbackReason.NO_FIX -> "默认北京中心 · 暂无定位 fix · 后备估算"
                LocationFallbackReason.FRAMEWORK_ERROR -> "默认北京中心 · 定位读取失败 · 后备估算"
                null -> "默认北京中心 · 后备估算"
            }
        }
        return "路线来源：$locationText · $methodText · 不含实时路况"
    }
}
