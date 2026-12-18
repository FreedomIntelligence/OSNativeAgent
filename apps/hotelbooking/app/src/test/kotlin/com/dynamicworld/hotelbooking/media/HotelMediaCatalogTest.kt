package com.dynamicworld.hotelbooking.media

import com.dynamicworld.hotelbooking.media.HotelMediaCatalog.RoomKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HotelMediaCatalogTest {
    @Test
    fun everyBenchmarkPropertyGetsAStableDistinctFamily() {
        val rows = listOf(
            Triple(1L, "Grand Bund Hotel", "modern"),
            Triple(2L, "Riverside Garden Hotel", "modern"),
            Triple(3L, "Metro Budget Hotel", "budget"),
            Triple(4L, "Airport Garden Hotel", "standard"),
        )
        val keys = rows.map { (id, name, key) ->
            HotelMediaCatalog.canonicalPropertyKey(id, name, key)
        }
        assertEquals(4, keys.toSet().size)
        assertEquals(HotelMediaCatalog.GRAND_BUND, keys[0])
        assertEquals(HotelMediaCatalog.RIVERSIDE_GARDEN, keys[1])
        assertEquals(HotelMediaCatalog.METRO_BUDGET, keys[2])
        assertEquals(HotelMediaCatalog.AIRPORT_GARDEN, keys[3])
    }

    @Test
    fun roomKeysPreservePropertyIdentityAndRoomSemantics() {
        val standard = HotelMediaCatalog.roomPhotoKey(
            HotelMediaCatalog.RIVERSIDE_GARDEN,
            RoomKind.STANDARD,
        )
        val deluxe = HotelMediaCatalog.roomPhotoKey(
            HotelMediaCatalog.RIVERSIDE_GARDEN,
            RoomKind.DELUXE,
        )
        assertEquals("property_riverside_garden_room_standard", standard)
        assertEquals("property_riverside_garden_room_deluxe", deluxe)
        assertNotEquals(
            HotelMediaCatalog.roomAsset(standard).key,
            HotelMediaCatalog.roomAsset(deluxe).key,
        )
    }

    @Test
    fun galleryNeverCrossesAPropertyFamily() {
        HotelMediaCatalog.propertyKeys.forEach { propertyKey ->
            val gallery = HotelMediaCatalog.gallery(propertyKey)
            assertEquals(7, gallery.size)
            assertTrue(gallery.all { it.familyKey == propertyKey })
            assertEquals(
                HotelMediaCatalog.propertyHero(propertyKey).key,
                gallery.first().key,
            )
            assertEquals(listOf("exterior", "lobby", "facility"), gallery.take(3).map { it.role })
            assertTrue(gallery.any { it.role == "standard" })
            assertTrue(gallery.any { it.role == "deluxe" })
        }
        assertTrue(
            HotelMediaCatalog.amenityAsset(HotelMediaCatalog.METRO_BUDGET, "breakfast") != null
        )
        assertNull(
            HotelMediaCatalog.amenityAsset(HotelMediaCatalog.GRAND_BUND, "breakfast")
        )
    }

    @Test
    fun roomExamplesDoNotCertifyTheSelectedOfferBedLayout() {
        val key = HotelMediaCatalog.roomPhotoKey(HotelMediaCatalog.RIVERSIDE_GARDEN, RoomKind.STANDARD)
        val description = HotelMediaCatalog.roomImageDescription(key)
        assertTrue(description.contains("Hotel room example: Garden twin room"))
        assertTrue(description.contains("Layout and beds may differ"))
        assertTrue(!description.contains("City King"))
        assertEquals("property_riverside_garden_room_standard", key)
    }

    @Test
    fun airportRoomPhotoLabelsDescribeTheTwoBedsVisibleInTheAssets() {
        val gallery = HotelMediaCatalog.gallery(HotelMediaCatalog.AIRPORT_GARDEN)
        assertEquals("Compact twin room", gallery.first { it.role == "hero" }.label)
        assertEquals("Business twin room", gallery.first { it.role == "standard" }.label)
        assertTrue(gallery.filter { it.role in setOf("hero", "standard", "deluxe") }.none {
            it.label.contains("king", ignoreCase = true)
        })
    }
}
