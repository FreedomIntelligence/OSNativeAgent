package com.phoneuse.mdidi.location

/** A pickup must not silently become a saved address or an old location fix. */
object PickupLocationPolicy {
    const val MAX_FIX_AGE_MS = 120_000L

    fun usable(latitude: Double, longitude: Double, accuracyMeters: Float, ageMs: Long): Boolean =
        latitude.isFinite() && longitude.isFinite() &&
            latitude in -90.0..90.0 && longitude in -180.0..180.0 &&
            accuracyMeters.isFinite() && accuracyMeters >= 0f &&
            ageMs in 0..MAX_FIX_AGE_MS
}
