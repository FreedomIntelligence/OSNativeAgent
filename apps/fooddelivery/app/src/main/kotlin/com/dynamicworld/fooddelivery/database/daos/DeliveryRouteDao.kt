package com.dynamicworld.fooddelivery.database.daos

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.dynamicworld.fooddelivery.database.entities.DeliveryRoute

@Dao
interface DeliveryRouteDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(row: DeliveryRoute)

    @Update
    suspend fun update(row: DeliveryRoute)

    @Query("SELECT * FROM delivery_routes ORDER BY route_id")
    suspend fun getAll(): List<DeliveryRoute>

    @Query("SELECT * FROM delivery_routes WHERE route_id = :routeId")
    suspend fun getById(routeId: String): DeliveryRoute?

    @Query("SELECT * FROM delivery_routes WHERE assignment_id = :assignmentId LIMIT 1")
    suspend fun getByAssignment(assignmentId: String): DeliveryRoute?

    @Query("DELETE FROM delivery_routes")
    suspend fun deleteAll()
}
