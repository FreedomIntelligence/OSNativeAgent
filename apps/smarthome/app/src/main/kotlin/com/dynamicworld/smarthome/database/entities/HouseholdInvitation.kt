package com.dynamicworld.smarthome.database.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

/** Outgoing/incoming invitation lifecycle; delivery itself stays at the Android share boundary. */
@Entity(tableName = "household_invitations")
data class HouseholdInvitation(
    @PrimaryKey val invitation_id: String,
    val invitee_name: String,
    val invitee_contact: String,
    val role: String,
    val direction: String = "outgoing",
    val status: String = "pending",
    val invited_by: String,
    val created_at: Long,
    val updated_at: Long,
)
