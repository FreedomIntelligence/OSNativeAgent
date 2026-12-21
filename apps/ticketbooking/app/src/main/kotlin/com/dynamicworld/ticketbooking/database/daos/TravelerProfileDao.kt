package com.dynamicworld.ticketbooking.database.daos

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.dynamicworld.ticketbooking.database.entities.TravelerProfile
import kotlinx.coroutines.flow.Flow

@Dao
interface TravelerProfileDao {
    @Query("SELECT * FROM traveler_profiles WHERE traveler_id = 'traveler_default' LIMIT 1")
    fun observeDefault(): Flow<TravelerProfile?>

    @Query("SELECT * FROM traveler_profiles ORDER BY updated_at DESC")
    fun getAll(): List<TravelerProfile>

    @Query("SELECT * FROM traveler_profiles ORDER BY updated_at DESC")
    fun observeAll(): Flow<List<TravelerProfile>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsert(profile: TravelerProfile)

    @Query("DELETE FROM traveler_profiles")
    fun deleteAll()
}
