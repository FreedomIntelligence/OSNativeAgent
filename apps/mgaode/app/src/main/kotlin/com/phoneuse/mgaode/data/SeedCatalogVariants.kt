package com.phoneuse.mgaode.data

import com.google.gson.Gson

object SeedCatalogVariants {
    const val VOLUNTEER_PARKS = "volunteer_ambiguous_parks_v1"

    const val MANAGEMENT_LOCATIONS = "management_locations_v3"

    fun assetPath(variant: String): String {
        require(variant in setOf(VOLUNTEER_PARKS, MANAGEMENT_LOCATIONS)) { "unsupported map catalog variant" }
        return "seed_variants/$variant.json"
    }

    fun fromSource(source: String?): String? = when (source) {
        "${SeedBaselineCodec.SOURCE}#$VOLUNTEER_PARKS" -> VOLUNTEER_PARKS
        "${SeedBaselineCodec.SOURCE}#$MANAGEMENT_LOCATIONS" -> MANAGEMENT_LOCATIONS
        else -> null
    }

    fun merge(base: SeedBundle, variant: String, bytes: ByteArray): SeedBundle {
        assetPath(variant)
        val additions = Gson().fromJson(bytes.toString(Charsets.UTF_8), Array<POI>::class.java)
        require(additions != null && additions.size in 1..20) { "invalid catalog additions" }
        require(additions.all { it.id > 0 && it.city.isNotBlank() && it.address.isNotBlank() }) {
            "catalog POIs require identity and distinguishing location"
        }
        val expanded = base.data.copy(
            pois = base.data.pois + additions,
            seedVersion = "${base.data.seedVersion}.$variant",
        )
        return SeedBaselineCodec.parse(
            Gson().toJson(expanded).toByteArray(Charsets.UTF_8),
            "${SeedBaselineCodec.SOURCE}#$variant",
        )
    }
}
