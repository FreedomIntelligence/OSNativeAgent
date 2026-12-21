package com.phoneuse.mgaode.app

import com.phoneuse.mgaode.data.GeoPoint
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

sealed interface GeoLaunchTarget {
    data class Search(val query: String, val center: GeoPoint?) : GeoLaunchTarget
    data class Route(val destinationLabel: String, val destination: GeoPoint) : GeoLaunchTarget
}

data class GeoLaunchRequest(
    val token: Long,
    val target: GeoLaunchTarget,
)

/** Small parser for the standard geo: URI forms used by Android map Intents. */
object GeoIntentParser {
    private val COORDINATES = Regex("^\\s*(-?\\d+(?:\\.\\d+)?)\\s*,\\s*(-?\\d+(?:\\.\\d+)?)\\s*$")
    private val COORDINATE_QUERY = Regex("^\\s*(-?\\d+(?:\\.\\d+)?)\\s*,\\s*(-?\\d+(?:\\.\\d+)?)(?:\\((.+)\\))?\\s*$")

    fun parse(rawUri: String?): GeoLaunchTarget? {
        val raw = rawUri?.trim().orEmpty()
        if (!raw.startsWith("geo:", ignoreCase = true)) return null
        val payload = raw.substringAfter(':')
        val coordinateText = payload.substringBefore('?')
        val uriCenter = parseCoordinates(coordinateText)
        val query = queryParameter(payload.substringAfter('?', ""), "q")
        if (query.isNotBlank()) {
            val coordinateQuery = COORDINATE_QUERY.matchEntire(query)
            if (coordinateQuery != null) {
                val queryPoint = point(
                    coordinateQuery.groupValues[1].toDoubleOrNull(),
                    coordinateQuery.groupValues[2].toDoubleOrNull(),
                )
                val label = coordinateQuery.groupValues.getOrNull(3).orEmpty().trim()
                if (queryPoint != null && label.isBlank()) {
                    return GeoLaunchTarget.Route(destinationLabel(queryPoint), queryPoint)
                }
                if (queryPoint != null && label.isNotBlank()) {
                    return GeoLaunchTarget.Search(label, queryPoint)
                }
            }
            // Android commonly uses geo:0,0?q=... to mean "search near the current
            // location". The zero pair is a URI sentinel here, not a real map center.
            val searchCenter = uriCenter?.takeUnless { it.latitude == 0.0 && it.longitude == 0.0 }
            return GeoLaunchTarget.Search(query.take(MAX_QUERY_CHARS), searchCenter)
        }
        return uriCenter?.let { GeoLaunchTarget.Route(destinationLabel(it), it) }
    }

    private fun parseCoordinates(value: String): GeoPoint? {
        val match = COORDINATES.matchEntire(value) ?: return null
        return point(match.groupValues[1].toDoubleOrNull(), match.groupValues[2].toDoubleOrNull())
    }

    private fun point(latitude: Double?, longitude: Double?): GeoPoint? {
        if (latitude == null || longitude == null) return null
        return runCatching { GeoPoint(latitude, longitude) }.getOrNull()
    }

    private fun queryParameter(query: String, target: String): String {
        for (part in query.split('&')) {
            val key = part.substringBefore('=')
            if (key != target) continue
            val encoded = part.substringAfter('=', "")
            return runCatching {
                URLDecoder.decode(encoded, StandardCharsets.UTF_8.name())
            }.getOrDefault("").trim()
        }
        return ""
    }

    private fun destinationLabel(point: GeoPoint): String = "${point.latitude},${point.longitude}"

    private const val MAX_QUERY_CHARS = 300
}
