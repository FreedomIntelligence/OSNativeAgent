package com.dynamicworld.hotelbooking.database.daos

import androidx.room.*
import com.dynamicworld.hotelbooking.database.entities.ScopedHandle

@Dao
interface ScopedHandleDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(handle: ScopedHandle)

    @Query("SELECT * FROM scoped_handles WHERE handle = :handle")
    suspend fun getByHandle(handle: String): ScopedHandle?

    @Query("SELECT * FROM scoped_handles WHERE entity_type = :entityType AND entity_id = :entityId LIMIT 1")
    suspend fun getByEntity(entityType: String, entityId: Long): ScopedHandle?

    @Query("DELETE FROM scoped_handles")
    suspend fun deleteAll()
}
