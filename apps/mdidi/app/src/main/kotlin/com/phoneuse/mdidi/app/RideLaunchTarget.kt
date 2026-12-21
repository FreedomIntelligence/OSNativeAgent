package com.phoneuse.mdidi.app

import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

data class RideLinkRequest(
    val fromLatitude: Double,
    val fromLongitude: Double,
    val toLatitude: Double,
    val toLongitude: Double,
    val productCategory: String?,
)

data class RideLaunchTarget(
    val route: String,
    val rideRequest: RideLinkRequest? = null,
) {
    companion object {
        val Home = RideLaunchTarget("home")
    }
}

/** Parse only the two product-owned mdidi links; malformed/untrusted links fail to Home. */
fun parseRideLaunchTarget(raw: String?): RideLaunchTarget {
    if (raw.isNullOrBlank()) return RideLaunchTarget.Home
    val uri = runCatching { URI(raw) }.getOrNull() ?: return RideLaunchTarget.Home
    if (uri.scheme != "mdidi") return RideLaunchTarget.Home
    return when (uri.host) {
        "order" -> {
            val orderId = uri.path.orEmpty().trim('/').toIntOrNull()?.takeIf { it > 0 }
                ?: return RideLaunchTarget.Home
            RideLaunchTarget("ride_in_progress/$orderId")
        }
        "ride" -> parseRideRequest(uri)?.let { RideLaunchTarget("ride_link", it) }
            ?: RideLaunchTarget.Home
        else -> RideLaunchTarget.Home
    }
}

private fun parseRideRequest(uri: URI): RideLinkRequest? {
    val values = uri.rawQuery.orEmpty().split('&')
        .filter(String::isNotBlank)
        .mapNotNull { part ->
            val pieces = part.split('=', limit = 2)
            val name = decode(pieces[0]) ?: return@mapNotNull null
            val value = decode(pieces.getOrElse(1) { "" }) ?: return@mapNotNull null
            name to value
        }
        .toMap()
    val fromLat = values["from_lat"]?.toDoubleOrNull()?.takeIf { it in -90.0..90.0 } ?: return null
    val fromLng = values["from_lng"]?.toDoubleOrNull()?.takeIf { it in -180.0..180.0 } ?: return null
    val toLat = values["to_lat"]?.toDoubleOrNull()?.takeIf { it in -90.0..90.0 } ?: return null
    val toLng = values["to_lng"]?.toDoubleOrNull()?.takeIf { it in -180.0..180.0 } ?: return null
    val category = values["product_category"]?.trim()?.takeIf { it.isNotEmpty() && it.length <= 500 }
    return RideLinkRequest(fromLat, fromLng, toLat, toLng, category)
}

private fun decode(value: String): String? = runCatching {
    URLDecoder.decode(value, StandardCharsets.UTF_8.name())
}.getOrNull()
