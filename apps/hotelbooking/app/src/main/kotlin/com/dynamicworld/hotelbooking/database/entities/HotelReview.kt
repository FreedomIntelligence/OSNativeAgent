package com.dynamicworld.hotelbooking.database.entities

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "hotel_reviews", indices = [Index("hotel_id")])
data class HotelReview(
    @PrimaryKey val review_id: String,
    val hotel_id: Long,
    val author: String,
    val rating: Double,
    val title: String,
    val body: String,
    val traveler_type: String,
    val stay_date: String,
    val verified_stay: Boolean = true,
    val helpful_count: Int = 0,
    val created_at: Long,
)
