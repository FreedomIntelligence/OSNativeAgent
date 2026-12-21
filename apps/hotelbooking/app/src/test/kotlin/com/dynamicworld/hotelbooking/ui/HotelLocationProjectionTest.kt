package com.dynamicworld.hotelbooking.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class HotelLocationProjectionTest {
    @Test
    fun productBaselineShanghaiLocationProjectsToInventoryLanguage() {
        assertEquals("Shanghai", nearestHotelInventoryCity(31.2304, 121.4737))
    }

    @Test
    fun supportedScenarioMarketsProjectWithinNearbyRadius() {
        assertEquals("Chengdu", nearestHotelInventoryCity(30.66, 104.08))
        assertEquals("San Francisco", nearestHotelInventoryCity(37.80, -122.42))
        assertEquals("Los Angeles", nearestHotelInventoryCity(34.05, -118.25))
        assertEquals("Denver", nearestHotelInventoryCity(39.75, -105.00))
    }

    @Test
    fun unsupportedLocationNeverLeaksCoordinatesOrPretendsAllInventoryIsNearby() {
        assertEquals("", nearestHotelInventoryCity(39.9042, 116.4074))
        assertEquals("", nearestHotelInventoryCity(51.5074, -0.1278))
    }
}
