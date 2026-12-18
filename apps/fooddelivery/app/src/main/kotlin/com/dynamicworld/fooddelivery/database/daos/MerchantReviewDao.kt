package com.dynamicworld.fooddelivery.database.daos

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.dynamicworld.fooddelivery.database.entities.MerchantReview

@Dao
interface MerchantReviewDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(review: MerchantReview)

    @Query("SELECT * FROM merchant_reviews ORDER BY created_at DESC, review_id ASC")
    suspend fun getAll(): List<MerchantReview>

    @Query("SELECT * FROM merchant_reviews WHERE restaurant_id = :restaurantId ORDER BY created_at DESC, review_id ASC")
    suspend fun getByRestaurant(restaurantId: Long): List<MerchantReview>

    @Query("SELECT * FROM merchant_reviews WHERE review_id = :reviewId LIMIT 1")
    suspend fun getById(reviewId: String): MerchantReview?

    @Query("DELETE FROM merchant_reviews")
    suspend fun deleteAll()
}
