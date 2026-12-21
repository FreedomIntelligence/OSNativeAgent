package com.dynamicworld.smarthome.database.daos

import androidx.room.*
import com.dynamicworld.smarthome.database.entities.ScopedHandle

@Dao
interface ScopedHandleDao {
    @Query("SELECT * FROM scoped_handles ORDER BY created_at ASC")
    suspend fun getAll(): List<ScopedHandle>

    @Query("SELECT * FROM scoped_handles WHERE handle = :handle LIMIT 1")
    suspend fun getByHandle(handle: String): ScopedHandle?

    @Query("SELECT * FROM scoped_handles WHERE raw_id = :rawId AND scope = :scope LIMIT 1")
    suspend fun getByRawIdAndScope(rawId: String, scope: String): ScopedHandle?

    @Query("SELECT * FROM scoped_handles WHERE task_id = :taskId")
    suspend fun getHandlesForTask(taskId: String): List<ScopedHandle>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(handle: ScopedHandle)

    @Query("DELETE FROM scoped_handles WHERE task_id = :taskId")
    suspend fun deleteForTask(taskId: String)

    @Query("DELETE FROM scoped_handles")
    suspend fun deleteAll()
}
