package com.dynamicworld.hotelbooking.domain

/** Both booking and cancellation review use the same wall-clock allowance. */
internal object HotelQuoteLifetime {
    private const val DURATION_MS = 15 * 60 * 1000L
    fun expiresAt(issuedAt: Long): Long = issuedAt + DURATION_MS
    fun isExpired(now: Long, expiresAt: Long): Boolean = now > expiresAt
}
