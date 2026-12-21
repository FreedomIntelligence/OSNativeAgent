package com.dynamicworld.hotelbooking.database.daos

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.dynamicworld.hotelbooking.database.entities.HotelReview
import kotlinx.coroutines.flow.Flow

@Dao
interface HotelReviewDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(review: HotelReview)

    @Query("SELECT * FROM hotel_reviews WHERE hotel_id = :hotelId ORDER BY created_at DESC")
    suspend fun getForHotel(hotelId: Long): List<HotelReview>

    @Query("SELECT * FROM hotel_reviews WHERE hotel_id = :hotelId ORDER BY created_at DESC")
    fun observeForHotel(hotelId: Long): Flow<List<HotelReview>>

    @Query("SELECT * FROM hotel_reviews ORDER BY hotel_id, created_at DESC")
    suspend fun getAll(): List<HotelReview>

    @Query("DELETE FROM hotel_reviews")
    suspend fun deleteAll()
}
