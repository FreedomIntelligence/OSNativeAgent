package com.dynamicworld.smarthome.domain

/** Pure receipt projection shared by runtime code and JVM regression tests. */
object RoutineRunStatus {
    fun project(actionCount: Int, successCount: Int): String {
        require(actionCount >= 0) { "actionCount must be non-negative" }
        require(successCount in 0..actionCount) { "successCount must be within actionCount" }
        return when {
            actionCount == 0 || successCount == 0 -> "failed"
            successCount == actionCount -> "succeeded"
            else -> "partial"
        }
    }
}
