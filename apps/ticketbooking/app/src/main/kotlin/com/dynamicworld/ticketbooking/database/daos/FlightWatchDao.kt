package com.dynamicworld.ticketbooking.database.daos

import androidx.room.*
import com.dynamicworld.ticketbooking.database.entities.FlightWatch
import kotlinx.coroutines.flow.Flow

@Dao
interface FlightWatchDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE) fun insert(watch: FlightWatch): Long
    @Query("SELECT * FROM flight_watches WHERE trip_id = :id") fun get(id: String): FlightWatch?
    @Query("SELECT * FROM flight_watches ORDER BY flight_date, trip_id") fun all(): List<FlightWatch>
    @Query("SELECT * FROM flight_watches ORDER BY flight_date, trip_id") fun observeAll(): Flow<List<FlightWatch>>
    @Query("DELETE FROM flight_watches WHERE trip_id = :id") fun delete(id: String): Int
    @Query("DELETE FROM flight_watches") fun deleteAll()
}
