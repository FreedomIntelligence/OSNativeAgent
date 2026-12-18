package com.dynamicworld.hotelbooking.database.daos

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.dynamicworld.hotelbooking.database.entities.HotelAlertSubscription
import kotlinx.coroutines.flow.Flow

@Dao
interface HotelAlertSubscriptionDao {
    @Query("SELECT * FROM hotel_alert_subscriptions ORDER BY hotel_id")
    fun observeAll(): Flow<List<HotelAlertSubscription>>

    @Query("SELECT * FROM hotel_alert_subscriptions ORDER BY hotel_id")
    suspend fun getAll(): List<HotelAlertSubscription>

    @Query("SELECT * FROM hotel_alert_subscriptions WHERE hotel_id = :hotelId LIMIT 1")
    suspend fun getByHotelId(hotelId: Long): HotelAlertSubscription?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: HotelAlertSubscription)
}
