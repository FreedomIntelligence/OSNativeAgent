package com.phoneuse.mdidi.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class RideQuotePolicyTest {
    @Test
    fun `known benchmark route is fixed`() {
        val quote = RideQuotePolicy.route("三里屯太古里", "中关村软件园二期")

        assertEquals(25.0, quote.distanceKm, 0.0)
        assertEquals(35, quote.durationMinutes)
        assertEquals("seed_route_matrix_v1", quote.method)
    }

    @Test
    fun `coordinate route is deterministic`() {
        val from = RidePoint(39.934, 116.454)
        val to = RidePoint(39.991, 116.271)

        assertEquals(
            RideQuotePolicy.route("A", "B", from, to),
            RideQuotePolicy.route("A", "B", from, to),
        )
    }

    @Test
    fun `trace id is stable and route scoped`() {
        val from = RidePoint(39.934, 116.454)
        val to = RidePoint(39.991, 116.271)

        val first = RideQuotePolicy.traceId("三里屯", from, "中关村", to)
        val replay = RideQuotePolicy.traceId("三里屯", from, "中关村", to)
        val other = RideQuotePolicy.traceId("三里屯", from, "国贸", to)

        assertEquals(first, replay)
        assertNotEquals(first, other)
    }

    @Test
    fun `product category and price text follow skill contract`() {
        val products = RideQuotePolicy.products(
            listOf(VehicleType(2, "滴滴快车", "推荐", 12.0, 1.9, "6秒")),
            RideRouteQuote(25.0, 35, "seed_route_matrix_v1"),
        )

        assertEquals("滴滴快车", products.single().productName)
        assertEquals("vehicle_2", products.single().productCategory)
        assertEquals("59.5", products.single().priceText)
    }

    @Test
    fun `visible and committed price share one rounded quote`() {
        val product = RideQuotePolicy.products(
            listOf(VehicleType(1, "特惠快车", "推荐", 10.0, 1.6, "5秒")),
            RideRouteQuote(41.1, 78, "haversine_road_factor_v1"),
        ).single()

        assertEquals(75.8, product.price, 0.0)
        assertEquals("75.8", product.priceText)
    }
}
