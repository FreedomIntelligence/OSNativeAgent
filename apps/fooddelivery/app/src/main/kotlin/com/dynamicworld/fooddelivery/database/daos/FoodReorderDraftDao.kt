package com.dynamicworld.fooddelivery.database.daos

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.dynamicworld.fooddelivery.database.entities.FoodReorderDraft

@Dao
interface FoodReorderDraftDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(draft: FoodReorderDraft)

    @Query("SELECT * FROM food_reorder_drafts ORDER BY updated_at DESC")
    suspend fun getAll(): List<FoodReorderDraft>

    @Query("SELECT * FROM food_reorder_drafts WHERE source_order_id = :orderId LIMIT 1")
    suspend fun getBySourceOrder(orderId: Long): FoodReorderDraft?

    @Query("DELETE FROM food_reorder_drafts")
    suspend fun deleteAll()
}
