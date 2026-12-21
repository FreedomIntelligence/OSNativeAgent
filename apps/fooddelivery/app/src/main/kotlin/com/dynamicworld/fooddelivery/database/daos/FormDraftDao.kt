package com.dynamicworld.fooddelivery.database.daos

import androidx.room.*
import com.dynamicworld.fooddelivery.database.entities.FormDraft

@Dao
interface FormDraftDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(formDraft: FormDraft): Long

    @Query("SELECT * FROM form_drafts ORDER BY updated_at DESC")
    suspend fun getAll(): List<FormDraft>

    @Query("DELETE FROM form_drafts")
    suspend fun deleteAll()
}
