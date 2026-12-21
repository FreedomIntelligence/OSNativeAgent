package com.dynamicworld.healthmanager.domain

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Deterministic, user-visible time policy for Health records in benchmark worlds. */
object HealthReadingTimePolicy {
    const val TIME_ZONE_ID = "UTC"

    fun measurementTimestamp(payloadTimestamp: Long?, occurredAt: Long): Long =
        payloadTimestamp?.takeIf { it > 0L } ?: occurredAt

    fun dateTime(timestamp: Long): String =
        SimpleDateFormat("MMM d, yyyy · HH:mm 'UTC'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone(TIME_ZONE_ID)
        }.format(Date(timestamp))
}
