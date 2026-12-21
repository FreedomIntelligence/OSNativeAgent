package com.phoneuse.mdidi.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RideLocationResolverTest {
    private val locations = listOf(
        Location(
            id = 15,
            name = "上海浦东国际机场T2",
            address = "上海市浦东新区启航路900号",
            city = "上海市",
            latitude = 31.1443,
            longitude = 121.8083,
        ),
        Location(
            id = 16,
            name = "外滩",
            address = "上海市黄浦区中山东一路",
            city = "上海市",
            latitude = 31.24,
            longitude = 121.49,
        ),
    )

    @Test
    fun resolvesImportedCoordinatesToCanonicalProductLocations() {
        val origin = RideLocationResolver.resolve(RidePoint(31.24, 121.49), locations)
        val destination = RideLocationResolver.resolve(RidePoint(31.1443, 121.8083), locations)

        assertEquals("外滩", origin.name)
        assertEquals(16, origin.canonicalLocationId)
        assertEquals("上海浦东国际机场T2", destination.name)
        assertEquals(15, destination.canonicalLocationId)
    }

    @Test
    fun doesNotMislabelAnUnknownCoordinate() {
        val result = RideLocationResolver.resolve(RidePoint(39.0, 116.0), locations)

        assertEquals("地图选点", result.name)
        assertNull(result.canonicalLocationId)
    }
}
