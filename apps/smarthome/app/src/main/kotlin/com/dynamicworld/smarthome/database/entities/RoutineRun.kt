package com.dynamicworld.smarthome.database.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

/** Immutable receipt for one explicit routine execution attempt. */
@Entity(tableName = "routine_runs")
data class RoutineRun(
    @PrimaryKey val run_id: String,
    val routine_id: String,
    val routine_title: String,
    val routine_kind: String,
    val actor: String,
    val status: String,
    val target_count: Int,
    val action_count: Int,
    val success_count: Int,
    val results_json: String,
    val started_at: Long,
    val completed_at: Long,
)
