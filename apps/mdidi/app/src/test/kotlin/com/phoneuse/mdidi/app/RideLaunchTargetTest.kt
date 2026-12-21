package com.phoneuse.mdidi.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RideLaunchTargetTest {
    @Test
    fun parsesGeneratedRideLink() {
        val target = parseRideLaunchTarget(
            "mdidi://ride?from_lat=39.934&from_lng=116.454&to_lat=40.05&to_lng=116.284&product_category=vehicle_1",
        )

        assertEquals("ride_link", target.route)
        assertEquals(39.934, target.rideRequest?.fromLatitude ?: 0.0, 0.000001)
        assertEquals(116.284, target.rideRequest?.toLongitude ?: 0.0, 0.000001)
        assertEquals("vehicle_1", target.rideRequest?.productCategory)
    }

    @Test
    fun parsesOrderVerificationLink() {
        assertEquals("ride_in_progress/10001", parseRideLaunchTarget("mdidi://order/10001").route)
    }

    @Test
    fun rejectsIncompleteOrForeignLinks() {
        assertEquals(RideLaunchTarget.Home, parseRideLaunchTarget("https://example.com/order/10001"))
        assertEquals(RideLaunchTarget.Home, parseRideLaunchTarget("mdidi://order/-1"))
        val incomplete = parseRideLaunchTarget("mdidi://ride?from_lat=39.9")
        assertEquals("home", incomplete.route)
        assertNull(incomplete.rideRequest)
    }
}
