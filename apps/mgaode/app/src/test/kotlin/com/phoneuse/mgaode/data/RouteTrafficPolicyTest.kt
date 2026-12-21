package com.phoneuse.mgaode.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RouteTrafficPolicyTest {
    @Test
    fun normalizesModesAndTraffic() {
        assertEquals("driving", RouteTrafficPolicy.normalizeMode("驾车"))
        assertEquals("transit", RouteTrafficPolicy.normalizeMode("transit"))
        assertEquals(RouteTrafficPolicy.CONGESTED, RouteTrafficPolicy.normalizeTrafficLevel("拥堵"))
        assertNull(RouteTrafficPolicy.normalizeTrafficLevel("封路"))
    }

    @Test
    fun parsesSeedDurations() {
        assertEquals(34, RouteTrafficPolicy.parseDurationMinutes("34分钟"))
        assertEquals(69, RouteTrafficPolicy.parseDurationMinutes("1小时9分"))
        assertEquals(120, RouteTrafficPolicy.parseDurationMinutes("2小时"))
        assertNull(RouteTrafficPolicy.parseDurationMinutes("马上"))
    }

    @Test
    fun effectiveOptionsUpdateOnlyPrimaryOptionOfTheCorrectMode() {
        val options = listOf(
            RouteOption("transit", "42分钟", "9.5公里", "6元", 0, "原方案"),
            RouteOption("transit", "65分钟", "11公里", "6元", 0, "备选"),
            RouteOption("driving", "34分钟", "12公里", "0元", 8, "驾车"),
        )
        val effective = RouteTrafficPolicy.effectiveOptions(options, "transit", 70, "congested", "线路检修")
        assertEquals("70分钟", effective[0].duration)
        assertEquals("线路检修", effective[0].description)
        assertEquals(options.drop(1), effective.drop(1))
        assertEquals("42分钟", options[0].duration)
        assertEquals(effective, RouteTrafficPolicy.effectiveOptions(effective, "transit", 70, "congested", "线路检修"))
    }
}
