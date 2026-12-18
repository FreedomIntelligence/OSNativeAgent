package com.dynamicworld.smarthome.database.daos

import androidx.room.*
import com.dynamicworld.smarthome.database.entities.MockPermission

@Dao
interface MockPermissionDao {
    @Query("SELECT * FROM mock_permissions WHERE app_id = :appId AND permission = :permission LIMIT 1")
    suspend fun getPermission(appId: String, permission: String): MockPermission?

    @Query("SELECT * FROM mock_permissions WHERE app_id = :appId")
    suspend fun getPermissionsForApp(appId: String): List<MockPermission>

    @Query("SELECT * FROM mock_permissions ORDER BY updated_at DESC")
    suspend fun getAll(): List<MockPermission>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(permission: MockPermission)

    @Update
    suspend fun update(permission: MockPermission)

    @Query("UPDATE mock_permissions SET status = :status, updated_at = :updatedAt WHERE app_id = :appId AND permission = :permission")
    suspend fun updatePermissionStatus(appId: String, permission: String, status: String, updatedAt: Long)

    @Query("DELETE FROM mock_permissions")
    suspend fun deleteAll()
}
