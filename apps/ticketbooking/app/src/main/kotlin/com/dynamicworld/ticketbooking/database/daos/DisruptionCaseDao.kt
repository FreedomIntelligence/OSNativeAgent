package com.dynamicworld.ticketbooking.database.daos

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.dynamicworld.ticketbooking.database.entities.DisruptionCase
import kotlinx.coroutines.flow.Flow

@Dao
interface DisruptionCaseDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insert(case: DisruptionCase)

    @Update
    fun update(case: DisruptionCase)

    @Query("SELECT * FROM disruption_cases WHERE order_id = :orderId ORDER BY opened_at DESC LIMIT 1")
    fun getLatestForOrder(orderId: String): DisruptionCase?

    @Query("SELECT * FROM disruption_cases WHERE case_id = :caseId LIMIT 1")
    fun getById(caseId: String): DisruptionCase?

    @Query("SELECT * FROM disruption_cases ORDER BY opened_at DESC")
    fun getAll(): List<DisruptionCase>

    @Query("SELECT * FROM disruption_cases ORDER BY opened_at DESC")
    fun observeAll(): Flow<List<DisruptionCase>>

    @Query("DELETE FROM disruption_cases")
    fun deleteAll()
}
