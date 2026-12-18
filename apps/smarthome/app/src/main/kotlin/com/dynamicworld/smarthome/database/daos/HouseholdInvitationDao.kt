package com.dynamicworld.smarthome.database.daos

import androidx.room.*
import com.dynamicworld.smarthome.database.entities.HouseholdInvitation
import kotlinx.coroutines.flow.Flow

@Dao
interface HouseholdInvitationDao {
    @Query("SELECT * FROM household_invitations ORDER BY updated_at DESC")
    fun observeAll(): Flow<List<HouseholdInvitation>>

    @Query("SELECT * FROM household_invitations ORDER BY updated_at DESC")
    suspend fun getAll(): List<HouseholdInvitation>

    @Query("SELECT * FROM household_invitations WHERE invitation_id = :invitationId LIMIT 1")
    suspend fun getById(invitationId: String): HouseholdInvitation?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(invitation: HouseholdInvitation)

    @Query("DELETE FROM household_invitations WHERE invitation_id = :invitationId")
    suspend fun delete(invitationId: String)

    @Query("DELETE FROM household_invitations")
    suspend fun deleteAll()
}
