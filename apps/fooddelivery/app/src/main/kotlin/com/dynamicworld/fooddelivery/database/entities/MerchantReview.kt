package com.dynamicworld.fooddelivery.database.entities

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/** Canonical public merchant feedback. This is separate from the current user's order rating. */
@Entity(
    tableName = "merchant_reviews",
    foreignKeys = [
        ForeignKey(
            entity = Restaurant::class,
            parentColumns = ["restaurant_id"],
            childColumns = ["restaurant_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("restaurant_id")],
)
data class MerchantReview(
    @PrimaryKey val review_id: String,
    val restaurant_id: Long,
    val author_name: String,
    val stars: Int,
    val comment: String,
    val verified_order: Boolean = true,
    val created_at: Long,
    val updated_at: Long,
    val resource_version: Int = 1,
)
