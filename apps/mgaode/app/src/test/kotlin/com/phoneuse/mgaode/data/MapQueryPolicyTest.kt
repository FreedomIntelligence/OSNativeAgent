package com.phoneuse.mgaode.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MapQueryPolicyTest {
    @Test
    fun haversineMatchesKnownBeijingScale() {
        val tiananmen = GeoPoint(39.9087, 116.3975)
        val forbiddenCity = GeoPoint(39.9163, 116.3972)

        val meters = MapQueryPolicy.haversineMeters(tiananmen, forbiddenCity)

        assertTrue(meters in 830.0..860.0)
        assertEquals("845米", MapQueryPolicy.formatDistance(meters))
    }

    @Test
    fun nearbyIsNearestFirstAndHonorsRadius() {
        val origin = GeoPoint(39.9, 116.4)
        val near = poi(1, "近处餐厅", "餐饮", 39.9005, 116.4005)
        val far = poi(2, "远处餐厅", "餐饮", 39.92, 116.42)
        val other = poi(3, "便利店", "购物", 39.9001, 116.4001)

        val results = MapQueryPolicy.nearby(
            pois = listOf(far, other, near),
            origin = origin,
            category = "餐饮",
            radiusMeters = 5_000.0,
        )

        assertEquals(listOf(1, 2), results.map { it.poi.id })
        assertTrue(results[0].distanceMeters < results[1].distanceMeters)
    }

    @Test
    fun locationChangeCanReverseNearbyOrdering() {
        val west = poi(1, "西侧", "餐饮", 39.9, 116.39)
        val east = poi(2, "东侧", "餐饮", 39.9, 116.41)

        val fromWest = MapQueryPolicy.rankByDistance(listOf(east, west), GeoPoint(39.9, 116.389))
        val fromEast = MapQueryPolicy.rankByDistance(listOf(east, west), GeoPoint(39.9, 116.411))

        assertEquals(1, fromWest.first().poi.id)
        assertEquals(2, fromEast.first().poi.id)
    }

    @Test
    fun resolveIsDeterministicAndDoesNotReturnFallbackNoise() {
        val exact = poi(2, "朝阳医院", "医院", 39.92, 116.45)
        val partial = poi(1, "北京朝阳医院东院", "医院", 39.93, 116.46)
        val unrelated = poi(3, "人民公园", "景点", 39.90, 116.40)

        val matches = MapQueryPolicy.resolvePlace(listOf(partial, unrelated, exact), "朝阳医院")

        assertEquals(listOf(2, 1), matches.map { it.poi.id })
        assertTrue(matches.all { it.distanceMeters < 0.0 })
    }

    @Test
    fun cityMatchingSupportsOnlySeededBilingualAliases() {
        assertTrue(MapQueryPolicy.cityMatches("上海", "Shanghai"))
        assertTrue(MapQueryPolicy.cityMatches("北京市", "beijing"))
        assertTrue(!MapQueryPolicy.cityMatches("上海", "Beijing"))
    }

    @Test
    fun visiblePoiAliasResolvesWithoutRandomFallback() {
        val bund = poi(19, "上海外滩", "景点", 31.24, 121.49).copy(
            city = "上海",
            tags = listOf("地标", "Bund", "The Bund"),
        )
        val unrelated = poi(1, "人民公园", "景点", 39.90, 116.40)

        assertEquals(19, MapQueryPolicy.resolvePlace(listOf(unrelated, bund), "The Bund").single().poi.id)
        assertTrue(MapQueryPolicy.resolvePlace(listOf(unrelated, bund), "imaginary-place-123").isEmpty())
    }

    @Test
    fun routeEstimateIsExplicitlyModeBased() {
        val from = GeoPoint(39.9, 116.4)
        val to = GeoPoint(39.91, 116.41)

        val walking = MapQueryPolicy.estimateRoute(from, to, "步行")
        val driving = MapQueryPolicy.estimateRoute(from, to, "驾车")

        assertEquals("walking", walking.mode)
        assertEquals("driving", driving.mode)
        assertEquals(MapQueryPolicy.ROUTE_METHOD_HEURISTIC, driving.method)
        assertTrue(walking.estimatedDurationMinutes > driving.estimatedDurationMinutes)
    }

    @Test
    fun routeEstimateReusesSeedMatrixForCoordinatesNearKnownPois() {
        // A restaurant and the landmark intentionally share the same coordinates.
        // Route resolution must not let the lower POI id hide the route endpoint.
        val restaurant = poi(6, "麦当劳(三里屯店)", "餐饮", 39.934, 116.454)
        val sanlitun = poi(15, "三里屯太古里", "景点", 39.934, 116.454)
        val work = poi(36, "中关村软件园", "办公", 40.05, 116.284)
        val route = RouteSet(
            id = 11,
            startName = sanlitun.name,
            endName = work.name,
            options = listOf(RouteOption("driving", "35分钟", "25公里", "", 0, "基准路线")),
        )

        val estimate = MapQueryPolicy.estimateRoute(
            from = GeoPoint(39.9341, 116.4541),
            to = GeoPoint(40.0501, 116.2841),
            requestedMode = "驾车",
            pois = listOf(work, sanlitun, restaurant),
            routes = listOf(route),
        )

        assertEquals(MapQueryPolicy.ROUTE_METHOD_SEED_MATRIX, estimate.method)
        assertEquals(11, estimate.seedRouteId)
        assertEquals("三里屯太古里", estimate.resolvedOriginName)
        assertEquals("中关村软件园", estimate.resolvedDestinationName)
        assertEquals(35, estimate.estimatedDurationMinutes)
        assertEquals(25_000.0, estimate.estimatedDistanceMeters, 0.0)
    }

    @Test
    fun routeEstimateKeepsHeuristicWhenCoordinatesDoNotMatchSeedRoute() {
        val sanlitun = poi(15, "三里屯太古里", "景点", 39.934, 116.454)
        val work = poi(36, "中关村软件园", "办公", 40.05, 116.284)
        val route = RouteSet(
            id = 11,
            startName = sanlitun.name,
            endName = work.name,
            options = listOf(RouteOption("driving", "35分钟", "25公里", "", 0, "基准路线")),
        )

        val estimate = MapQueryPolicy.estimateRoute(
            from = GeoPoint(39.90, 116.40),
            to = GeoPoint(39.91, 116.41),
            requestedMode = "driving",
            pois = listOf(work, sanlitun),
            routes = listOf(route),
        )

        assertEquals(MapQueryPolicy.ROUTE_METHOD_HEURISTIC, estimate.method)
    }

    @Test
    fun routeQueryUsesTheSameEffectiveDurationAsThePublicOption() {
        val start = poi(15, "三里屯太古里", "景点", 39.934, 116.454)
        val end = poi(11, "故宫博物院", "景点", 39.916, 116.397)
        val baseline = RouteSet(1, start.name, end.name, listOf(
            RouteOption("transit", "42分钟", "9.5公里", "6元", 0, "原方案"),
            RouteOption("driving", "34分钟", "12公里", "0元", 8, "驾车"),
        ))
        val changed = baseline.copy(options = RouteTrafficPolicy.effectiveOptions(
            baseline.options, "transit", 70, "congested", "线路检修",
        ))
        fun query(route: RouteSet, mode: String) = MapQueryPolicy.estimateRoute(
            GeoPoint(start.latitude, start.longitude), GeoPoint(end.latitude, end.longitude),
            mode, listOf(start, end), listOf(route),
        )
        assertEquals(42, query(baseline, "transit").estimatedDurationMinutes)
        assertEquals(70, query(changed, "transit").estimatedDurationMinutes)
        assertEquals(34, query(changed, "driving").estimatedDurationMinutes)
        assertEquals(1, query(changed, "transit").seedRouteId)
    }

    private fun poi(
        id: Int,
        name: String,
        category: String,
        latitude: Double,
        longitude: Double,
    ) = POI(
        id = id,
        name = name,
        category = category,
        subCategory = category,
        rating = 4.5,
        reviewCount = 10,
        address = "测试地址$id",
        phone = "",
        city = "北京",
        district = "测试区",
        latitude = latitude,
        longitude = longitude,
        openTime = "全天",
        priceRange = "",
        distance = "seed-distance",
        tags = listOf(category),
    )
}
