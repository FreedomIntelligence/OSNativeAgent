package com.phoneuse.mgaode.data

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SeedCatalogVariantsTest {
    private val base = SeedBaselineCodec.parse(File("src/main/assets/seed.json").readBytes())
    private val variant = SeedCatalogVariants.VOLUNTEER_PARKS
    private val bytes = File("src/main/assets/${SeedCatalogVariants.assetPath(variant)}").readBytes()

    @Test
    fun variantPreservesBaselineAndAddsDistinguishableParksAndShop() {
        val expanded = SeedCatalogVariants.merge(base, variant, bytes)
        assertEquals(base.data.pois, expanded.data.pois.take(base.data.pois.size))
        assertEquals(base.data.routes, expanded.data.routes)
        val parks = expanded.data.pois.filter { it.name.contains("软件园") && it.subCategory == "科技园区" }
        assertEquals(setOf(36, 901), parks.map { it.id }.toSet())
        assertEquals(setOf("北京", "上海"), parks.map { it.city }.toSet())
        assertEquals(setOf(36, 901, 902), MapQueryPolicy.resolvePlace(expanded.data.pois, "软件园").map { it.poi.id }.toSet())
        assertTrue(expanded.data.pois.single { it.id == 902 }.subCategory == "书店")
        assertNotEquals(base.sha256, expanded.sha256)
        assertEquals(expanded.sha256, SeedCatalogVariants.merge(base, variant, bytes).sha256)
        assertEquals(variant, SeedCatalogVariants.fromSource(expanded.source))
        assertNull(SeedCatalogVariants.fromSource(base.source))
    }

    @Test
    fun managementVariantHasDistinctArrivalStationsAndPublicHome() {
        val name = SeedCatalogVariants.MANAGEMENT_LOCATIONS
        val data = File("src/main/assets/${SeedCatalogVariants.assetPath(name)}").readBytes()
        val expanded = SeedCatalogVariants.merge(base, name, data)
        assertEquals(name, SeedCatalogVariants.fromSource(expanded.source))
        assertEquals(setOf(911, 912), expanded.data.pois.filter { it.name.startsWith("杭州") && it.category == "交通" }.map { it.id }.toSet())
        assertEquals("北京市朝阳区望京街10号", expanded.data.pois.single { it.id == 914 }.address)
        assertEquals(base.data.routes, expanded.data.routes)
        assertEquals(expanded.data.pois.size, expanded.data.pois.map { it.id }.toSet().size)
    }

    @Test
    fun unknownVariantAndIdentityCollisionAreRejected() {
        assertThrows(IllegalArgumentException::class.java) { SeedCatalogVariants.assetPath("../../other") }
        val collision = bytes.toString(Charsets.UTF_8).replace("\"id\": 901", "\"id\": 36")
        assertThrows(IllegalArgumentException::class.java) {
            SeedCatalogVariants.merge(base, variant, collision.toByteArray(Charsets.UTF_8))
        }
    }
}
