package com.dynamicworld.fooddelivery.database.daos

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.dynamicworld.fooddelivery.database.entities.DeliveryAssignment

@Dao
interface DeliveryAssignmentDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(row: DeliveryAssignment)

    @Update
    suspend fun update(row: DeliveryAssignment)

    @Query("SELECT * FROM delivery_assignments ORDER BY assigned_at, assignment_id")
    suspend fun getAll(): List<DeliveryAssignment>

    @Query("SELECT * FROM delivery_assignments WHERE assignment_id = :assignmentId")
    suspend fun getById(assignmentId: String): DeliveryAssignment?

    @Query("SELECT * FROM delivery_assignments WHERE order_id = :orderId LIMIT 1")
    suspend fun getByOrder(orderId: Long): DeliveryAssignment?

    @Query("SELECT * FROM delivery_assignments WHERE route_id = :routeId LIMIT 1")
    suspend fun getByRoute(routeId: String): DeliveryAssignment?

    @Query("DELETE FROM delivery_assignments")
    suspend fun deleteAll()
}
