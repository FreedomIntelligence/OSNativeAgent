package com.dynamicworld.hotelbooking.domain

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.math.roundToLong

/** Business-date projection for the frozen Dynamic Mobile World clock. */
internal fun logicalUtcDate(logicalTimeMs: Long): LocalDate =
    Instant.ofEpochMilli(logicalTimeMs).atZone(ZoneOffset.UTC).toLocalDate()

/**
 * Hotel cancellation policy evaluated at logical world time, independent of
 * the emulator timezone and wall clock used for Android transport metadata.
 */
internal fun hotelCancellationTermsAtLogicalTime(
    status: String,
    totalPrice: Double,
    checkInDate: String,
    logicalTimeMs: Long,
): Pair<Long, Long> {
    val totalPriceMinor = (totalPrice * 100.0).roundToLong()
    if (status in setOf("pending", "pending_payment", "failed", "cancelled", "refund_pending", "refunded")) {
        return 0L to 0L
    }
    val beforeCheckIn = logicalUtcDate(logicalTimeMs).isBefore(LocalDate.parse(checkInDate))
    return if (beforeCheckIn) totalPriceMinor to 0L else 0L to totalPriceMinor
}
