package com.dynamicworld.smarthome.database.daos

import androidx.room.*
import com.dynamicworld.smarthome.database.entities.FormDraft

@Dao
interface FormDraftDao {
    @Query("SELECT * FROM form_drafts ORDER BY created_at DESC")
    suspend fun getAllFormDrafts(): List<FormDraft>

    @Query("SELECT * FROM form_drafts WHERE device_id = :deviceId ORDER BY created_at DESC LIMIT 1")
    suspend fun getLatestFormDraftForDevice(deviceId: String): FormDraft?

    @Insert
    suspend fun insert(formDraft: FormDraft): Long

    @Query("DELETE FROM form_drafts")
    suspend fun deleteAll()
}
