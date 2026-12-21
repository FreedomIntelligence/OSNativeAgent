package com.dynamicworld.hotelbooking

import com.dynamicworld.hotelbooking.database.entities.Booking
import com.dynamicworld.hotelbooking.domain.logicalUtcDate
import java.time.LocalDate

private val HISTORY_STATUSES = setOf("cancelled", "refunded", "completed", "failed")

internal fun isBookingHistoryAtLogicalTime(
    booking: Booking,
    logicalTimeMs: Long,
): Boolean {
    if (booking.status in HISTORY_STATUSES) return true
    if (logicalTimeMs <= 0L) return false
    return runCatching {
        LocalDate.parse(booking.check_out_date).isBefore(logicalUtcDate(logicalTimeMs))
    }.getOrDefault(false)
}
