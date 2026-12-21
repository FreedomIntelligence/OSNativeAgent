package com.dynamicworld.calendar.database.daos

import androidx.room.*
import com.dynamicworld.calendar.database.entities.ScopedHandle

@Dao
interface ScopedHandleDao {
    @Query("SELECT * FROM scoped_handles")
    suspend fun getAll(): List<ScopedHandle>

    @Query("SELECT * FROM scoped_handles WHERE handle = :handle LIMIT 1")
    suspend fun getByHandle(handle: String): ScopedHandle?

    @Query("SELECT * FROM scoped_handles WHERE raw_id = :rawId LIMIT 1")
    suspend fun getByRawId(rawId: String): ScopedHandle?

    @Query("SELECT COUNT(*) FROM scoped_handles WHERE handle_type = :handleType")
    suspend fun countByType(handleType: String): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(handle: ScopedHandle): Long

    @Delete
    suspend fun delete(handle: ScopedHandle)

    @Query("DELETE FROM scoped_handles")
    suspend fun deleteAll()
}
