package com.phoneuse.mgaode.data

import com.google.gson.Gson
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

data class SeedData(
    val pois: List<POI>,
    val hotels: List<Hotel>,
    val routes: List<RouteSet>,
    val reviews: List<Review>,
    val messages: List<Message> = emptyList(),
    val seedVersion: String = "",
    val schemaVersion: Int = 0,
)

data class SeedBundle(
    val data: SeedData,
    val source: String,
    val sha256: String,
)

data class SeedProvenance(
    val seedVersion: String,
    val seedSchemaVersion: Int,
    val databaseSchemaVersion: Int,
    val source: String,
    val seedSha256: String,
    val resetGeneration: Long,
    val poiCount: Int,
    val routeCount: Int,
)

/** Android-free parsing and validation performed before RESET mutates sqlite. */
object SeedBaselineCodec {
    const val SOURCE = "asset:seed.json"
    const val SUPPORTED_SCHEMA_VERSION = 1

    fun parse(bytes: ByteArray, source: String = SOURCE): SeedBundle {
        val data = try {
            Gson().fromJson(
                String(bytes, StandardCharsets.UTF_8),
                SeedData::class.java,
            ) ?: throw IllegalArgumentException("seed JSON is empty")
        } catch (failure: Exception) {
            throw IllegalArgumentException("seed JSON cannot be parsed", failure)
        }
        try {
            validate(data)
        } catch (failure: Exception) {
            throw IllegalArgumentException("seed JSON does not satisfy schema", failure)
        }
        return SeedBundle(data, source, sha256(bytes))
    }

    private fun validate(data: SeedData) {
        require(data.seedVersion.matches(Regex("^[a-zA-Z0-9._-]{1,80}$"))) {
            "seedVersion is missing or invalid"
        }
        require(data.schemaVersion == SUPPORTED_SCHEMA_VERSION) {
            "unsupported seed schemaVersion ${data.schemaVersion}"
        }
        require(data.pois.isNotEmpty()) { "seed POIs are empty" }
        require(data.routes.isNotEmpty()) { "seed routes are empty" }
        require(data.pois.map(POI::id).distinct().size == data.pois.size) { "duplicate POI id" }
        require(data.routes.map(RouteSet::id).distinct().size == data.routes.size) { "duplicate route id" }
        data.pois.forEach {
            GeoPoint(it.latitude, it.longitude)
            require(it.name.isNotBlank()) { "POI ${it.id} has no name" }
        }
        data.routes.forEach {
            require(it.startName.isNotBlank() && it.endName.isNotBlank()) { "route ${it.id} has no endpoint" }
            require(it.options.isNotEmpty()) { "route ${it.id} has no option" }
        }
    }

    private fun sha256(bytes: ByteArray): String {
        val hex = "0123456789abcdef"
        return buildString(64) {
            MessageDigest.getInstance("SHA-256").digest(bytes).forEach { byte ->
                val value = byte.toInt() and 0xff
                append(hex[value ushr 4])
                append(hex[value and 0x0f])
            }
        }
    }
}
