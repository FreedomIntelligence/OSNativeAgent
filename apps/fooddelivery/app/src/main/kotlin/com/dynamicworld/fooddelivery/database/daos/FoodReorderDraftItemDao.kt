package com.dynamicworld.fooddelivery.database.daos

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.dynamicworld.fooddelivery.database.entities.FoodReorderDraftItem

@Dao
interface FoodReorderDraftItemDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(item: FoodReorderDraftItem)

    @Query("SELECT * FROM food_reorder_draft_items WHERE draft_id = :draftId ORDER BY draft_item_id")
    suspend fun getForDraft(draftId: String): List<FoodReorderDraftItem>

    @Query("SELECT * FROM food_reorder_draft_items ORDER BY draft_id, draft_item_id")
    suspend fun getAll(): List<FoodReorderDraftItem>

    @Query("DELETE FROM food_reorder_draft_items WHERE draft_id = :draftId")
    suspend fun deleteForDraft(draftId: String)

    @Query("DELETE FROM food_reorder_draft_items")
    suspend fun deleteAll()
}
