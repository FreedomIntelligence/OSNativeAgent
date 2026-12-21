package com.dynamicworld.smarthome.database.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * The identity of the home shown across Home, Automations and Household.
 *
 * This deliberately lives in the canonical Room projection rather than in a
 * UI preference: an evaluator, another surface, or an OS-native agent must
 * observe the same home identity after a restart.
 */
@Entity(tableName = "home_profile")
data class HomeProfile(
    @PrimaryKey val home_id: String = "primary_home",
    val name: String,
    val created_at: Long,
    val updated_at: Long,
)
