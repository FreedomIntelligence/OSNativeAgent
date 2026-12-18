package com.dynamicworld.ticketbooking.database.daos

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.dynamicworld.ticketbooking.database.entities.Trip
import kotlinx.coroutines.flow.Flow

@Dao
interface TripDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insert(trip: Trip)

    @Query("SELECT * FROM trips")
    fun getAll(): List<Trip>

    @Query("SELECT * FROM trips ORDER BY depart_ts ASC")
    fun observeAll(): Flow<List<Trip>>

    @Query("SELECT * FROM trips WHERE trip_id = :tripId LIMIT 1")
    fun getById(tripId: String): Trip?

    /**
     * Comparison query — the price-compare core. All filters optional (pass ""
     * or 0 to skip). sort: "price" | "duration" | "depart" (default price asc).
     */
    @Query(
        """
        SELECT * FROM trips
        WHERE (:mode = '' OR mode = :mode)
          AND (:origin = '' OR origin = :origin)
          AND (:destination = '' OR destination = :destination)
          AND (:maxPrice <= 0 OR price <= :maxPrice)
          AND (:cabinClass = '' OR cabin_class = :cabinClass)
          AND (:directOnly = 0 OR stops = 0)
          AND (:dateStartMs <= 0 OR depart_ts >= :dateStartMs)
          AND (:dateEndMs <= 0 OR depart_ts < :dateEndMs)
        ORDER BY
          CASE WHEN :sort = 'duration' THEN duration_min END ASC,
          CASE WHEN :sort = 'depart' THEN depart_ts END ASC,
          CASE WHEN :sort = 'price' OR :sort = '' THEN price END ASC
        """
    )
    fun search(
        mode: String,
        origin: String,
        destination: String,
        maxPrice: Double,
        cabinClass: String,
        directOnly: Int,
        dateStartMs: Long,
        dateEndMs: Long,
        sort: String
    ): List<Trip>

    @androidx.room.Update
    fun update(trip: Trip)

    @Query("DELETE FROM trips")
    fun deleteAll()
}
