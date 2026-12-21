package com.dynamicworld.fooddelivery.database.daos

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.dynamicworld.fooddelivery.database.entities.DeliveryCourier

@Dao
interface DeliveryCourierDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(row: DeliveryCourier)

    @Query("SELECT * FROM delivery_couriers ORDER BY display_name, courier_id")
    suspend fun getAll(): List<DeliveryCourier>

    @Query("SELECT * FROM delivery_couriers WHERE courier_id = :courierId")
    suspend fun getById(courierId: String): DeliveryCourier?

    @Query("DELETE FROM delivery_couriers")
    suspend fun deleteAll()
}
