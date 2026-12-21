package com.dynamicworld.smarthome.database.daos

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.dynamicworld.smarthome.database.entities.HomeProfile
import kotlinx.coroutines.flow.Flow

@Dao
interface HomeProfileDao {
    @Query("SELECT * FROM home_profile WHERE home_id = 'primary_home' LIMIT 1")
    fun observe(): Flow<HomeProfile?>

    @Query("SELECT * FROM home_profile WHERE home_id = 'primary_home' LIMIT 1")
    suspend fun get(): HomeProfile?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(profile: HomeProfile)

    @Query("DELETE FROM home_profile")
    suspend fun deleteAll()
}
