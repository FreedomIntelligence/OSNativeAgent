package org.osnative.alarm.data

import org.json.JSONArray
import org.json.JSONObject

data class AlarmRecord(
    val entityId: String,
    val alarmTime: Long,
    val alarmTitle: String,
    val alarmState: Int,
    val alarmSnoozeDuration: Double,
    val alarmSnoozeTotal: Double,
    val alarmSnoozeUsed: Int,
    val alarmRingDuration: Double,
    val daysOfWakeType: Int,
    val daysOfWeek: List<Int>,
    val nextTriggerAt: Long?,
    val resourceVersion: Int,
    val createdAt: Long,
    val updatedAt: Long,
    val nextTriggerIsSnooze: Boolean = false,
    val schedulingStatus: String = "scheduled",
    val schedulingError: String = "",
    val deliveryOutcome: String = "",
    val deliveryReason: String = "",
) {
    fun toJson(): JSONObject = JSONObject()
        .put("entityName", "Alarm")
        .put("entityId", entityId)
        .put("alarmTime", alarmTime)
        .put("alarmTitle", alarmTitle)
        .put("alarmState", alarmState)
        .put("alarmSnoozeDuration", alarmSnoozeDuration)
        .put("alarmSnoozeTotal", alarmSnoozeTotal)
        .put("alarmSnoozeUsed", alarmSnoozeUsed)
        .put("alarmRingDuration", alarmRingDuration)
        .put("daysOfWakeType", daysOfWakeType)
        .put("daysOfWeek", JSONArray(daysOfWeek))
        .put("nextTriggerAt", nextTriggerAt ?: JSONObject.NULL)
        .put("resourceVersion", resourceVersion)
        .put("createdAt", createdAt)
        .put("updatedAt", updatedAt)
        .put("nextTriggerIsSnooze", nextTriggerIsSnooze)
        .put("schedulingStatus", schedulingStatus)
        .put("schedulingError", schedulingError)
        .put("deliveryOutcome", deliveryOutcome)
        .put("deliveryReason", deliveryReason)
}

data class AlarmOperation(
    val operationId: String,
    val operationType: String,
    val fingerprint: String,
    val resultJson: String,
    val actor: String,
    val committedAt: Long,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("operation_id", operationId)
        .put("found", true)
        .put("operation_type", operationType)
        .put("actor", actor)
        .put("committed_at", committedAt)
        .put("result", JSONObject(resultJson))
}

/** A durable projection request; AlarmManager is an external system, not the database. */
data class AlarmScheduleRequest(
    val entityId: String,
    val resourceVersion: Int,
    val cancel: Boolean,
    val triggerAt: Long?,
    val isSnooze: Boolean,
    val attempts: Int,
    val lastError: String,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("entityId", entityId).put("resourceVersion", resourceVersion)
        .put("cancel", cancel).put("triggerAt", triggerAt ?: JSONObject.NULL)
        .put("isSnooze", isSnooze).put("attempts", attempts).put("lastError", lastError)
}
