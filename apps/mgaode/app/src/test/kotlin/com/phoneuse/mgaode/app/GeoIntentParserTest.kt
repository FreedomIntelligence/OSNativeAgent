package com.phoneuse.mgaode.app

import com.phoneuse.mgaode.data.GeoPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GeoIntentParserTest {
    @Test
    fun parsesQueryAndMapCenter() {
        val target = GeoIntentParser.parse("geo:39.9,116.4?q=%E9%99%84%E8%BF%91%E9%A4%90%E5%8E%85")

        assertTrue(target is GeoLaunchTarget.Search)
        target as GeoLaunchTarget.Search
        assertEquals("附近餐厅", target.query)
        assertEquals(GeoPoint(39.9, 116.4), target.center)
    }

    @Test
    fun zeroCoordinateQueryUsesCurrentLocation() {
        val target = GeoIntentParser.parse("geo:0,0?q=%E9%A4%90%E5%8E%85")

        assertEquals(GeoLaunchTarget.Search("餐厅", null), target)
    }

    @Test
    fun parsesCoordinateLabelForm() {
        val target = GeoIntentParser.parse("geo:0,0?q=39.9087,116.3975(%E5%A4%A9%E5%AE%89%E9%97%A8)")

        assertEquals(
            GeoLaunchTarget.Search("天安门", GeoPoint(39.9087, 116.3975)),
            target,
        )
    }

    @Test
    fun coordinateOnlyGoesToRouteSurface() {
        val target = GeoIntentParser.parse("geo:39.9087,116.3975")

        assertEquals(
            GeoLaunchTarget.Route("39.9087,116.3975", GeoPoint(39.9087, 116.3975)),
            target,
        )
    }

    @Test
    fun rejectsNonGeoAndOutOfRangeCoordinates() {
        assertNull(GeoIntentParser.parse("https://example.com"))
        assertNull(GeoIntentParser.parse("geo:190,200"))
    }
}
