package com.dynamicworld.smarthome.database.daos

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.dynamicworld.smarthome.database.entities.HouseholdDeviceAccess
import kotlinx.coroutines.flow.Flow

@Dao
interface HouseholdDeviceAccessDao {
    @Query("SELECT * FROM household_device_access ORDER BY member_id ASC, device_id ASC")
    fun observeAll(): Flow<List<HouseholdDeviceAccess>>

    @Query("SELECT * FROM household_device_access ORDER BY member_id ASC, device_id ASC")
    suspend fun getAll(): List<HouseholdDeviceAccess>

    @Query("SELECT * FROM household_device_access WHERE member_id = :memberId AND device_id = :deviceId LIMIT 1")
    suspend fun get(memberId: String, deviceId: String): HouseholdDeviceAccess?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(access: HouseholdDeviceAccess): Long

    @Query("""UPDATE household_device_access
        SET can_control = :canControl, source = :source, updated_by = :updatedBy,
            reason = :reason, resource_version = resource_version + 1, updated_at = :updatedAt
        WHERE access_id = :accessId AND resource_version = :expectedVersion""")
    suspend fun updateDecision(
        accessId: String,
        canControl: Int,
        source: String,
        updatedBy: String,
        reason: String?,
        expectedVersion: Long,
        updatedAt: Long,
    ): Int

    @Query("DELETE FROM household_device_access")
    suspend fun deleteAll()
}
