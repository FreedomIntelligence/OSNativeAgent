package com.phoneuse.mgaode.data

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SeedBaselineCodecTest {
    private val bundle: SeedBundle by lazy {
        SeedBaselineCodec.parse(File("src/main/assets/seed.json").readBytes())
    }

    @Test
    fun bundledSeedHasStableProvenanceAndRequiredRoute() {
        assertEquals("mgaode_seed_v2", bundle.data.seedVersion)
        assertEquals(1, bundle.data.schemaVersion)
        assertEquals(SeedBaselineCodec.SOURCE, bundle.source)
        assertTrue(bundle.sha256.matches(Regex("^[0-9a-f]{64}$")))
        assertEquals(42, bundle.data.pois.size)
        assertEquals(11, bundle.data.routes.size)

        val route = bundle.data.routes.single { it.id == 11 }
        val driving = route.options.single { it.mode == "driving" }
        assertEquals("三里屯太古里", route.startName)
        assertEquals("中关村软件园", route.endName)
        assertEquals("35分钟", driving.duration)
        assertEquals("25公里", driving.distance)
    }

    @Test
    fun visibleCompanyTagResolvesToWorkAndUsesRouteEleven() {
        val company = MapQueryPolicy.resolvePlace(bundle.data.pois, "公司").single()
        assertEquals(36, company.poi.id)
        assertTrue("公司" in company.poi.tags)

        val estimate = MapQueryPolicy.estimateRoute(
            from = GeoPoint(39.934, 116.454),
            to = GeoPoint(company.poi.latitude, company.poi.longitude),
            requestedMode = "driving",
            pois = bundle.data.pois,
            routes = bundle.data.routes,
        )
        assertEquals(MapQueryPolicy.ROUTE_METHOD_SEED_MATRIX, estimate.method)
        assertEquals(35, estimate.estimatedDurationMinutes)
        assertEquals(25_000.0, estimate.estimatedDistanceMeters, 0.0)
    }

    @Test
    fun visibleHomeAliasResolvesToTheCanonicalProfilePlace() {
        val home = MapQueryPolicy.resolvePlace(bundle.data.pois, "家").first()
        assertEquals(41, home.poi.id)
        assertEquals("100 Century Avenue, Pudong", home.poi.address)
        assertTrue(MapQueryPolicy.cityMatches(home.poi.city, "Shanghai"))
    }

    @Test
    fun invalidBundleIsRejectedBeforeDatabaseMutationCanStart() {
        val invalid = """{"schemaVersion":1,"pois":[],"hotels":[],"routes":[],"reviews":[]}"""
        assertThrows(IllegalArgumentException::class.java) {
            SeedBaselineCodec.parse(invalid.toByteArray())
        }
    }
}
