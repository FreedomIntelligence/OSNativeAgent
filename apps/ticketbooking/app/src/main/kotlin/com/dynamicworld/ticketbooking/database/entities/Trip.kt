package com.dynamicworld.ticketbooking.database.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * A bookable train run or flight, the search-result pool seeded at RESET.
 * The agent compares these along price / duration / depart time / cabin class /
 * stops (direct vs transfer) before picking one to book.
 */
@Entity(tableName = "trips")
data class Trip(
    @PrimaryKey val trip_id: String,        // "G123" / "CA1501"
    val mode: String,                        // "train" | "flight"
    val carrier: String,                     // "China Railway G123" / "Air China"
    val origin: String,                      // "Beijing"
    val destination: String,                 // "Shanghai"
    val depart_ts: Long,                     // epoch ms
    val arrive_ts: Long,                     // epoch ms
    val duration_min: Int,                   // minutes (denormalized for sorting)
    val cabin_class: String,                 // "second"|"first"|"business" (train) | "economy"|"business"|"first" (flight)
    val price: Double,
    val stops: Int = 0,                      // 0 = direct, >0 = transfers/layovers
    val seats_left: Int = 9,
    /** Carrier-owned journey state. This is intentionally separate from any
     * agent task state and can change while the app is closed. */
    val service_status: String = "scheduled", // scheduled|boarding|departed|arrived|cancelled
    val delay_min: Int = 0,
    val terminal: String = "",               // train platform or airport gate
    val arrival_terminal: String = "",
    val fare_brand: String = "Standard",
    val baggage_policy: String = "Personal item and cabin bag included",
    val change_policy: String = "Changes permitted before departure; fare difference may apply",
    val refund_policy: String = "Refundable before departure according to carrier rules",
    val status_reason: String = "",
    val resource_version: Int = 1,
    val last_updated_at: Long,
    val fare_options_json: String = com.dynamicworld.ticketbooking.domain.FlightFarePolicy.initialCatalog(mode),
    @androidx.room.ColumnInfo(defaultValue = "") val service_number: String = "",
    @androidx.room.ColumnInfo(defaultValue = "") val origin_station: String = "",
    @androidx.room.ColumnInfo(defaultValue = "") val destination_station: String = "",
)
