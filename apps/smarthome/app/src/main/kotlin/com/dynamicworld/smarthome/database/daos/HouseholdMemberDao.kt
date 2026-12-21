package com.dynamicworld.smarthome.database.daos

import androidx.room.*
import com.dynamicworld.smarthome.database.entities.HouseholdMember
import kotlinx.coroutines.flow.Flow

@Dao
interface HouseholdMemberDao {
    @Query("SELECT * FROM household_members ORDER BY is_current_user DESC, display_name ASC")
    fun observeAll(): Flow<List<HouseholdMember>>

    @Query("SELECT * FROM household_members ORDER BY is_current_user DESC, display_name ASC")
    suspend fun getAll(): List<HouseholdMember>

    @Query("SELECT * FROM household_members WHERE member_id = :memberId LIMIT 1")
    suspend fun getById(memberId: String): HouseholdMember?

    @Query("SELECT * FROM household_members WHERE is_current_user = 1 LIMIT 1")
    suspend fun getCurrentUser(): HouseholdMember?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(member: HouseholdMember)

    @Query("""UPDATE household_members
        SET role = :role, resource_version = resource_version + 1, updated_at = :updatedAt
        WHERE member_id = :memberId AND resource_version = :expectedVersion""")
    suspend fun updateRole(
        memberId: String,
        role: String,
        expectedVersion: Long,
        updatedAt: Long,
    ): Int

    @Query("""UPDATE household_members
        SET status = :status, revoked_at = :revokedAt, status_reason = :statusReason,
            resource_version = resource_version + 1, updated_at = :updatedAt
        WHERE member_id = :memberId AND resource_version = :expectedVersion""")
    suspend fun updateStatus(
        memberId: String,
        status: String,
        revokedAt: Long?,
        statusReason: String?,
        expectedVersion: Long,
        updatedAt: Long,
    ): Int

    @Query("DELETE FROM household_members WHERE member_id = :memberId")
    suspend fun delete(memberId: String)

    @Query("DELETE FROM household_members")
    suspend fun deleteAll()
}
