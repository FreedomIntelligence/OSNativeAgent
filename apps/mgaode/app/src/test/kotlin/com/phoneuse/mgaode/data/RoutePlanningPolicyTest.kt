package com.phoneuse.mgaode.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RoutePlanningPolicyTest {
    private val sanlitun = poi(15, "三里屯太古里", 39.934, 116.454)
    private val company = poi(36, "中关村软件园", 40.05, 116.284).copy(tags = listOf("公司"))
    private val route = RouteSet(
        id = 11,
        startName = sanlitun.name,
        endName = company.name,
        options = listOf(RouteOption("driving", "35分钟", "25公里", "", 0, "基准路线")),
    )

    @Test
    fun frameworkSanlitunLocationUsesTheSameSeedRouteAsAppFunctionPolicy() {
        val location = MapLocation(
            point = GeoPoint(39.934, 116.454),
            origin = LocationOrigin.FRAMEWORK,
            provider = "gps",
        )

        val plan = RoutePlanningPolicy.fromCurrentLocation(
            location = location,
            destination = GeoPoint(40.05, 116.284),
            destinationLabel = "40.05,116.284",
            requestedMode = "驾车",
            pois = listOf(company, sanlitun),
            routes = listOf(route),
        )

        assertEquals(MapQueryPolicy.ROUTE_METHOD_SEED_MATRIX, plan.method)
        assertEquals(11, plan.route.id)
        assertEquals("我的位置（三里屯太古里）", plan.route.startName)
        assertEquals("中关村软件园", plan.route.endName)
        assertEquals("35分钟", plan.route.options.single().duration)
        assertEquals("路线来源：系统定位 · 已匹配离线路线 · 不含实时路况", plan.sourceText)
    }

    @Test
    fun permissionFallbackIsVisibleAndCannotClaimAFrameworkFix() {
        val plan = RoutePlanningPolicy.fromCurrentLocation(
            location = SeedLocation.fallback(LocationFallbackReason.PERMISSION_REQUIRED),
            destination = GeoPoint(40.05, 116.284),
            destinationLabel = "中关村软件园",
            requestedMode = "driving",
            pois = listOf(company, sanlitun),
            routes = listOf(route),
        )

        assertEquals(MapQueryPolicy.ROUTE_METHOD_HEURISTIC, plan.method)
        assertTrue(plan.route.id < 0)
        assertNull(plan.route.options.singleOrNull { it.duration == "35分钟" })
        assertTrue(plan.sourceText.contains("未授予定位权限"))
        assertTrue(plan.sourceText.contains("后备估算"))
        assertTrue(!plan.sourceText.contains("路线来源：系统定位"))
    }

    @Test
    fun noFixFallbackNamesTheNoFixCondition() {
        val plan = RoutePlanningPolicy.fromCurrentLocation(
            location = SeedLocation.fallback(LocationFallbackReason.NO_FIX),
            destination = GeoPoint(40.05, 116.284),
            destinationLabel = "中关村软件园",
            requestedMode = "driving",
            pois = listOf(company, sanlitun),
            routes = listOf(route),
        )

        assertTrue(plan.sourceText.contains("暂无定位 fix"))
        assertTrue(plan.sourceText.contains("后备估算"))
    }

    @Test
    fun namedHangzhouStationsUseCoordinatesInsteadOfDemoRoutes() {
        val east = poi(501, "杭州东站", 30.291, 120.213)
        val city = poi(502, "杭州站", 30.246, 120.182)
        val hotel = poi(503, "杭州君悦酒店", 30.253, 120.164)
        val pois = listOf(east, city, hotel)
        val plans = listOf(east, city).map { origin ->
            RoutePlanningPolicy.fromNamedPlaces(
                origin.name, hotel.name, "公共交通", pois, emptyList(),
            )!!
        }
        assertEquals(listOf("8.5公里", "2.6公里"), plans.map { it.route.options.single().distance })
        assertEquals(listOf("19分钟", "6分钟"), plans.map { it.route.options.single().duration })
        assertEquals(listOf(east.name, city.name), plans.map { it.route.startName })
        assertTrue(plans[0].route.id != plans[1].route.id)
        for (plan in plans) {
            assertEquals(MapQueryPolicy.ROUTE_METHOD_HEURISTIC, plan.method)
            assertEquals(hotel.name, plan.route.endName)
            assertEquals("transit", plan.route.options.single().mode)
            assertEquals("", plan.route.options.single().cost)
            assertEquals("距离估算·不含实时路况", plan.route.options.single().description)
            assertTrue(plan.route.id < 0)
        }
    }

    @Test
    fun namedAliasesAndReverseDirectionPreserveSeedRouteAndCanonicalEndpoints() {
        val plan = RoutePlanningPolicy.fromNamedPlaces(
            "公司", sanlitun.name, "驾车", listOf(sanlitun, company), listOf(route),
        )!!
        assertEquals(MapQueryPolicy.ROUTE_METHOD_SEED_MATRIX, plan.method)
        assertEquals(11, plan.route.id)
        assertEquals(company.name, plan.route.startName)
        assertEquals(sanlitun.name, plan.route.endName)
        assertEquals("35分钟", plan.route.options.single().duration)
        assertEquals("25公里", plan.route.options.single().distance)
    }

    @Test
    fun modeWithoutASeedOptionStillGetsTheRequestedEstimate() {
        val plan = RoutePlanningPolicy.fromNamedPlaces(
            sanlitun.name, company.name, "公共交通", listOf(sanlitun, company), listOf(route),
        )!!
        assertEquals(MapQueryPolicy.ROUTE_METHOD_HEURISTIC, plan.method)
        assertEquals("transit", plan.route.options.single().mode)
    }

    @Test
    fun unknownOrEmptyEndpointsDoNotInventARoute() {
        for ((start, end) in listOf("" to company.name, "不存在的地点" to company.name,
                                   sanlitun.name to "", sanlitun.name to "不存在的地点")) {
            assertNull(RoutePlanningPolicy.fromNamedPlaces(
                start, end, "驾车", listOf(sanlitun, company), listOf(route),
            ))
        }
    }

    private fun poi(id: Int, name: String, latitude: Double, longitude: Double) = POI(
        id = id,
        name = name,
        category = "测试",
        subCategory = "测试",
        rating = 4.5,
        reviewCount = 1,
        address = "测试地址",
        phone = "",
        city = "北京",
        district = "测试区",
        latitude = latitude,
        longitude = longitude,
        openTime = "全天",
        priceRange = "",
        distance = "",
        tags = emptyList(),
    )
}
