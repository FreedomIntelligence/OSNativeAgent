package com.dynamicworld.hotelbooking.domain

import com.dynamicworld.hotelbooking.database.entities.Booking

/** Public, persisted booking details for the user's payment review. */
fun hotelCheckoutSummary(booking: Booking, location: String): String = buildString {
    appendLine(location.take(240))
    appendLine("${booking.check_in_date} to ${booking.check_out_date}")
    appendLine("${booking.num_rooms} room(s) · ${booking.num_guests} guest(s)")
    append(booking.room_name.take(240))
    if (booking.room_bed_config.isNotBlank()) append(" · ${booking.room_bed_config.take(240)}")
}.trim()
