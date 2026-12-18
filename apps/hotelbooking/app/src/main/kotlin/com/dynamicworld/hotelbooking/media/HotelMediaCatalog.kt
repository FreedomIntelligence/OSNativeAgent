package com.dynamicworld.hotelbooking.media

import com.dynamicworld.hotelbooking.R
import java.util.Locale

/**
 * Stable, product-level mapping between canonical media keys and bundled assets.
 *
 * The database stores keys from this catalogue. Compose and the capability
 * Provider both resolve those keys here, so property identity never depends on
 * list position or a screen-local fallback.
 */
object HotelMediaCatalog {
    const val GRAND_BUND = "property_grand_bund"
    const val RIVERSIDE_GARDEN = "property_riverside_garden"
    const val METRO_BUDGET = "property_metro_budget"
    const val AIRPORT_GARDEN = "property_airport_garden"

    enum class RoomKind(val keyPart: String) {
        STANDARD("standard"),
        DELUXE("deluxe"),
    }

    data class MediaAsset(
        val key: String,
        val familyKey: String,
        val role: String,
        val resourceName: String,
        val drawableRes: Int,
        val label: String,
    )

    private fun asset(
        family: String,
        role: String,
        resourceName: String,
        drawableRes: Int,
        label: String,
    ) = MediaAsset(
        key = "${family}_$role",
        familyKey = family,
        role = role,
        resourceName = resourceName,
        drawableRes = drawableRes,
        label = label,
    )

    private val families: LinkedHashMap<String, List<MediaAsset>> = linkedMapOf(
        GRAND_BUND to listOf(
            asset(GRAND_BUND, "exterior", "hotel_grand_bund_exterior_generated", R.drawable.hotel_grand_bund_exterior_generated, "Grand Bund Hotel exterior"),
            asset(GRAND_BUND, "lobby", "hotel_grand_bund_lobby_generated", R.drawable.hotel_grand_bund_lobby_generated, "Art Deco lobby"),
            asset(GRAND_BUND, "facility", "hotel_grand_bund_gym_generated", R.drawable.hotel_grand_bund_gym_generated, "City-view fitness room"),
            asset(GRAND_BUND, "hero", "hotel_grand_bund_hero_cc0", R.drawable.hotel_grand_bund_hero_cc0, "Warm king room"),
            asset(GRAND_BUND, "standard", "hotel_grand_bund_standard_cc0", R.drawable.hotel_grand_bund_standard_cc0, "City king room"),
            asset(GRAND_BUND, "deluxe", "hotel_grand_bund_deluxe_cc0", R.drawable.hotel_grand_bund_deluxe_cc0, "Deluxe twin room"),
            asset(GRAND_BUND, "detail", "hotel_grand_bund_detail_cc0", R.drawable.hotel_grand_bund_detail_cc0, "Room detail"),
        ),
        RIVERSIDE_GARDEN to listOf(
            asset(RIVERSIDE_GARDEN, "exterior", "hotel_riverside_garden_exterior_generated", R.drawable.hotel_riverside_garden_exterior_generated, "Riverside Garden Hotel exterior"),
            asset(RIVERSIDE_GARDEN, "lobby", "hotel_riverside_garden_reception_generated", R.drawable.hotel_riverside_garden_reception_generated, "Garden reception lobby"),
            asset(RIVERSIDE_GARDEN, "facility", "hotel_riverside_garden_lounge_generated", R.drawable.hotel_riverside_garden_lounge_generated, "Garden breakfast lounge"),
            asset(RIVERSIDE_GARDEN, "hero", "hotel_riverside_garden_hero_cc0", R.drawable.hotel_riverside_garden_hero_cc0, "Bright twin room"),
            asset(RIVERSIDE_GARDEN, "standard", "hotel_riverside_garden_standard_cc0", R.drawable.hotel_riverside_garden_standard_cc0, "Garden twin room"),
            asset(RIVERSIDE_GARDEN, "deluxe", "hotel_riverside_garden_deluxe_cc0", R.drawable.hotel_riverside_garden_deluxe_cc0, "Larger guest room"),
            asset(RIVERSIDE_GARDEN, "detail", "hotel_riverside_garden_detail_cc0", R.drawable.hotel_riverside_garden_detail_cc0, "Living area"),
        ),
        METRO_BUDGET to listOf(
            asset(METRO_BUDGET, "exterior", "hotel_metro_budget_exterior_generated", R.drawable.hotel_metro_budget_exterior_generated, "Metro Budget Hotel exterior"),
            asset(METRO_BUDGET, "lobby", "hotel_metro_budget_lounge_generated", R.drawable.hotel_metro_budget_lounge_generated, "Common work lounge"),
            asset(METRO_BUDGET, "facility", "hotel_metro_budget_gym_generated", R.drawable.hotel_metro_budget_gym_generated, "Compact fitness room"),
            asset(METRO_BUDGET, "hero", "hotel_metro_budget_hero_cc0", R.drawable.hotel_metro_budget_hero_cc0, "Twin room"),
            asset(METRO_BUDGET, "standard", "hotel_metro_budget_standard_cc0", R.drawable.hotel_metro_budget_standard_cc0, "Single room"),
            asset(METRO_BUDGET, "detail", "hotel_metro_budget_detail_cc0", R.drawable.hotel_metro_budget_detail_cc0, "Room storage"),
            asset(METRO_BUDGET, "breakfast", "hotel_metro_budget_breakfast_cc0", R.drawable.hotel_metro_budget_breakfast_cc0, "Breakfast service"),
            asset(METRO_BUDGET, "deluxe", "hotel_metro_budget_deluxe_cc0", R.drawable.hotel_metro_budget_deluxe_cc0, "Economy twin room"),
        ),
        AIRPORT_GARDEN to listOf(
            asset(AIRPORT_GARDEN, "exterior", "hotel_airport_garden_exterior_generated", R.drawable.hotel_airport_garden_exterior_generated, "Airport Garden Hotel exterior"),
            asset(AIRPORT_GARDEN, "lobby", "hotel_airport_garden_lobby_generated", R.drawable.hotel_airport_garden_lobby_generated, "Shuttle waiting lobby"),
            asset(AIRPORT_GARDEN, "facility", "hotel_airport_garden_breakfast_generated", R.drawable.hotel_airport_garden_breakfast_generated, "Early breakfast room"),
            asset(AIRPORT_GARDEN, "hero", "hotel_airport_garden_hero_cc0", R.drawable.hotel_airport_garden_hero_cc0, "Compact twin room"),
            asset(AIRPORT_GARDEN, "standard", "hotel_airport_garden_standard_cc0", R.drawable.hotel_airport_garden_standard_cc0, "Business twin room"),
            asset(AIRPORT_GARDEN, "deluxe", "hotel_airport_garden_deluxe_cc0", R.drawable.hotel_airport_garden_deluxe_cc0, "Deluxe twin room"),
            asset(AIRPORT_GARDEN, "detail", "hotel_airport_garden_detail_cc0", R.drawable.hotel_airport_garden_detail_cc0, "Lobby seating"),
        ),
    )

    private val assetsByKey = families.values.flatten().associateBy(MediaAsset::key)

    val propertyKeys: Set<String> = families.keys

    fun allAssets(): List<MediaAsset> = families.values.flatten()

    fun canonicalPropertyKey(hotelId: Long, name: String, requestedKey: String = ""): String {
        val requested = requestedKey.trim().lowercase(Locale.ROOT)
        if (requested in propertyKeys) return requested
        val normalizedName = name.lowercase(Locale.ROOT)
        return when {
            "grand bund" in normalizedName || "grand hotel" in normalizedName -> GRAND_BUND
            "riverside" in normalizedName || "beach" in normalizedName -> RIVERSIDE_GARDEN
            "metro" in normalizedName || "mountain" in normalizedName -> METRO_BUDGET
            "airport" in normalizedName -> AIRPORT_GARDEN
            requested == "budget" -> METRO_BUDGET
            requested == "modern" && hotelId % 4L == 2L -> RIVERSIDE_GARDEN
            requested == "modern" -> GRAND_BUND
            else -> when (Math.floorMod(hotelId - 1L, 4L).toInt()) {
                0 -> GRAND_BUND
                1 -> RIVERSIDE_GARDEN
                2 -> METRO_BUDGET
                else -> AIRPORT_GARDEN
            }
        }
    }

    fun isAcceptedPropertyInput(key: String): Boolean =
        key.trim().lowercase(Locale.ROOT) in propertyKeys + setOf("standard", "modern", "budget")

    fun roomPhotoKey(propertyKey: String, kind: RoomKind): String =
        "${canonicalPropertyKey(1L, "", propertyKey)}_room_${kind.keyPart}"

    fun propertyHero(propertyKey: String): MediaAsset =
        family(propertyKey).first { it.role == "exterior" }

    fun roomAsset(roomPhotoKey: String): MediaAsset {
        val normalized = roomPhotoKey.lowercase(Locale.ROOT)
        val directKey = normalized.replace("_room_standard", "_standard")
            .replace("_room_deluxe", "_deluxe")
        return assetsByKey[directKey]
            ?: when (normalized) {
                "deluxe" -> families.getValue(GRAND_BUND).first { it.role == "deluxe" }
                "budget" -> families.getValue(METRO_BUDGET).first { it.role == "standard" }
                else -> families.getValue(GRAND_BUND).first { it.role == "standard" }
            }
    }

    /** Bundled property photos illustrate rooms; they do not certify an offer's bed layout. */
    fun roomImageDescription(roomPhotoKey: String): String =
        "Hotel room example: ${roomAsset(roomPhotoKey).label}. Layout and beds may differ."

    fun gallery(propertyKey: String): List<MediaAsset> {
        val canonicalKey = canonicalPropertyKey(1L, "", propertyKey)
        return family(canonicalKey).filterNot {
            canonicalKey == METRO_BUDGET && it.role == "breakfast"
        }
    }

    fun amenityAsset(propertyKey: String, role: String): MediaAsset? =
        family(propertyKey).firstOrNull { it.role == role.lowercase(Locale.ROOT) }

    private fun family(propertyKey: String): List<MediaAsset> =
        families[canonicalPropertyKey(1L, "", propertyKey)] ?: families.getValue(GRAND_BUND)
}
