package com.phoneuse.mgaode.data

import org.junit.Assert.assertEquals
import org.junit.Test

class MapRadiusContractTest {
    @Test fun omissionUsesDefaultAndValidBoundaryIsKept() {
        assertEquals(5000.0, MapQueryPolicy.parseSearchRadius(null), 0.0)
        assertEquals(5000.0, MapQueryPolicy.parseSearchRadius(" "), 0.0)
        assertEquals(1.0, MapQueryPolicy.parseSearchRadius("1"), 0.0)
        assertEquals(200000.0, MapQueryPolicy.parseSearchRadius("200000"), 0.0)
    }
    @Test fun malformedOrOutOfRangeRadiusMustNotTurnIntoSuccessfulDefaultSearch() {
        for (value in listOf("abc", "NaN", "Infinity", "0", "-1", "200001")) {
            try { MapQueryPolicy.parseSearchRadius(value); throw AssertionError("Accepted $value") }
            catch (_: IllegalArgumentException) { }
        }
    }
}
