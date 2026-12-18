package com.dynamicworld.sms.database.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Canonical, stable identity for a conversation.
 *
 * Messages are immutable history.  The current group title and membership live
 * here so changing either does not manufacture a new thread or rewrite the
 * meaning of an older message.
 */
@Entity(tableName = "conversation_profiles")
data class ConversationProfile(
    @PrimaryKey val thread_id: String,
    val title: String = "",
    val participant_addresses: String,
    val resource_version: Long = 1,
    val created_at: Long = System.currentTimeMillis(),
    val updated_at: Long = created_at,
)
