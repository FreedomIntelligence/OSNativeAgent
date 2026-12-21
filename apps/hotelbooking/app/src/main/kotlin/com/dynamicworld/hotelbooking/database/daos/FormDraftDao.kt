package com.dynamicworld.hotelbooking.database.daos

import androidx.room.*
import com.dynamicworld.hotelbooking.database.entities.FormDraft

@Dao
interface FormDraftDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(formDraft: FormDraft): Long

    @Query("SELECT * FROM form_drafts ORDER BY updated_at DESC")
    suspend fun getAll(): List<FormDraft>

    @Query("SELECT * FROM form_drafts WHERE id = -1 LIMIT 1")
    suspend fun getGuiDraft(): FormDraft?

    @Query("DELETE FROM form_drafts")
    suspend fun deleteAll()
}
