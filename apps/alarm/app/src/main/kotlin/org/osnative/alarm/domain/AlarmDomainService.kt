package org.osnative.alarm.domain

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import org.json.JSONArray
import org.json.JSONObject
import org.osnative.alarm.AlarmContract
import org.osnative.alarm.data.AlarmOperation
import org.osnative.alarm.data.AlarmRecord
import org.osnative.alarm.data.AlarmStore
import org.osnative.alarm.scheduling.AlarmScheduler
import org.osnative.alarm.scheduling.AlarmRecoveryService
import java.security.MessageDigest
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.UUID

/** UI, AppFunctions, binding provider and receivers share this single mutation path. */
class AlarmDomainService(
    context: Context,
    private val store: AlarmStore = AlarmStore.get(context),
    private val scheduler: AlarmScheduler = AlarmScheduler(context),
    private val ringingSessions: AlarmRingingSessions = AlarmRingingSessions.process,
) {
    private val appContext = context.applicationContext

    fun list(): List<AlarmRecord> = store.list()
    fun get(entityId: String): AlarmRecord? = store.get(entityId)

    fun create(arguments: JSONObject, operationId: String, actor: String): JSONObject = synchronized(store) {
        val fingerprint = fingerprint(AlarmContract.CREATE_ALARM, arguments)
        replay(operationId, fingerprint)?.let { recoverPendingSchedules(); return@synchronized it }
        requireDeliveryAccess()
        val now = System.currentTimeMillis()
        val wakeType = arguments.optInt("daysOfWakeType", 0)
        val days = parseDays(arguments.opt("daysOfWeek")).takeIf { wakeType == 3 }.orEmpty()
        val time = parseStrictTime(arguments.getString("alarmTime"))
        val next = requireNotNull(AlarmSchedulePolicy.nextTrigger(time, wakeType, days.toSet(), now)) {
            "alarm has no future trigger under its repeat rule"
        }
        val template = AlarmRecord(
            entityId = "", alarmTime = time,
            alarmTitle = arguments.optString("alarmTitle", "闹钟").take(300), alarmState = 1,
            alarmSnoozeDuration = safeDuration(arguments.optDouble("alarmSnoozeDuration", 10.0), "alarmSnoozeDuration", 1.0, 1_440.0),
            alarmSnoozeTotal = safeDuration(arguments.optDouble("alarmSnoozeTotal", 3.0), "alarmSnoozeTotal", 0.0, 100.0),
            alarmSnoozeUsed = 0,
            alarmRingDuration = safeDuration(arguments.optDouble("alarmRingDuration", 20.0), "alarmRingDuration", 0.1, 180.0),
            daysOfWakeType = wakeType, daysOfWeek = days, nextTriggerAt = next,
            resourceVersion = 1, createdAt = now, updatedAt = now, schedulingStatus = "pending",
        )
        val result = commitProjection {
            val inserted = store.insert(template)
            store.queueSchedule(inserted)
            inserted.toJson().also { commit(operationId, AlarmContract.CREATE_ALARM, fingerprint, it, actor) }
        }
        // Android scheduling is external. A crash/failure here leaves a durable
        // request, not an unreceipted entity or a falsely rolled-back command.
        recoverPendingSchedules()
        notifyChanged()
        result
    }

    fun search(arguments: JSONObject): JSONObject? {
        val start = arguments.optString("startTime").takeIf(String::isNotBlank)?.let(::parseFlexibleTime)
        val end = arguments.optString("endTime").takeIf(String::isNotBlank)?.let(::parseFlexibleTime)
        var records = store.list().filter { item ->
            (!arguments.has("alarmState") || item.alarmState == arguments.getInt("alarmState")) &&
                (!arguments.has("daysOfWakeType") || item.daysOfWakeType == arguments.getInt("daysOfWakeType")) &&
                (start == null || (item.nextTriggerAt ?: item.alarmTime) >= start) &&
                (end == null || (item.nextTriggerAt ?: item.alarmTime) <= end)
        }
        records = when (arguments.optString("rangeType", "all")) {
            "next" -> records.filter { it.alarmState == 1 && it.schedulingStatus == "scheduled" &&
                (it.nextTriggerAt ?: Long.MIN_VALUE) >= System.currentTimeMillis() }
                .minByOrNull { it.nextTriggerAt ?: Long.MAX_VALUE }?.let(::listOf).orEmpty()
            "current" -> records.lastOrNull()?.let(::listOf).orEmpty()
            "all", "" -> records
            else -> throw IllegalArgumentException("rangeType must be all, next, or current")
        }
        return if (records.isEmpty()) null else JSONObject().put("items", JSONArray(records.map { it.toJson().toString() }))
    }

    fun modify(arguments: JSONObject, operationId: String, actor: String): JSONObject? = synchronized(store) {
        require(listOf("alarmTime", "alarmTitle", "alarmState", "daysOfWakeType", "daysOfWeek", "alarmSnoozeDuration", "alarmSnoozeTotal", "alarmRingDuration").any(arguments::has)) {
            "modify_alarm requires at least one editable field in addition to entityId"
        }
        val fingerprint = fingerprint(AlarmContract.MODIFY_ALARM, arguments)
        replay(operationId, fingerprint)?.let { recoverPendingSchedules(); return@synchronized it }
        val original = store.get(arguments.getString("entityId")) ?: return@synchronized null
        val newState = if (arguments.has("alarmState")) arguments.getInt("alarmState") else original.alarmState
        require(newState in 0..1) { "alarmState must be 0 or 1" }
        if (newState == 1) requireDeliveryAccess()
        val wakeType = if (arguments.has("daysOfWakeType")) arguments.getInt("daysOfWakeType") else original.daysOfWakeType
        val days = if (arguments.has("daysOfWeek")) parseDays(arguments.get("daysOfWeek")) else original.daysOfWeek
        val normalizedDays = days.takeIf { wakeType == 3 }.orEmpty()
        val time = if (arguments.has("alarmTime")) parseStrictTime(arguments.getString("alarmTime")) else original.alarmTime
        val now = System.currentTimeMillis()
        val next = if (newState == 1) requireNotNull(AlarmSchedulePolicy.nextTrigger(time, wakeType, normalizedDays.toSet(), now)) {
            "alarm has no future trigger under its repeat rule"
        } else null
        val updated = original.copy(
            alarmTime = time, alarmTitle = if (arguments.has("alarmTitle")) arguments.optString("alarmTitle").take(300) else original.alarmTitle,
            alarmState = newState,
            alarmSnoozeDuration = if (arguments.has("alarmSnoozeDuration")) safeDuration(arguments.getDouble("alarmSnoozeDuration"), "alarmSnoozeDuration", 1.0, 1_440.0) else original.alarmSnoozeDuration,
            alarmSnoozeTotal = if (arguments.has("alarmSnoozeTotal")) safeDuration(arguments.getDouble("alarmSnoozeTotal"), "alarmSnoozeTotal", 0.0, 100.0) else original.alarmSnoozeTotal,
            alarmSnoozeUsed = 0,
            alarmRingDuration = if (arguments.has("alarmRingDuration")) safeDuration(arguments.getDouble("alarmRingDuration"), "alarmRingDuration", 0.1, 180.0) else original.alarmRingDuration,
            daysOfWakeType = wakeType, daysOfWeek = normalizedDays, nextTriggerAt = next, nextTriggerIsSnooze = false,
            resourceVersion = original.resourceVersion + 1, updatedAt = now,
            schedulingStatus = "pending", schedulingError = "",
            deliveryOutcome = if (newState == 1) "" else original.deliveryOutcome,
            deliveryReason = if (newState == 1) "" else original.deliveryReason,
        )
        val result = commitProjection {
            check(store.update(updated)) { "alarm disappeared during update" }
            store.queueSchedule(updated)
            updated.toJson().also { commit(operationId, AlarmContract.MODIFY_ALARM, fingerprint, it, actor) }
        }
        recoverPendingSchedules()
        notifyChanged()
        result
    }

    fun delete(entityIds: List<String>, operationId: String, actor: String): JSONObject = synchronized(store) {
        val arguments = JSONObject().put("items", JSONArray(entityIds))
        val fingerprint = fingerprint(AlarmContract.DELETE_ALARM, arguments)
        replay(operationId, fingerprint)?.let { recoverPendingSchedules(); return@synchronized it }
        val result = commitProjection {
            entityIds.distinct().forEach { id -> store.queueCancel(id, (store.get(id)?.resourceVersion ?: 0) + 1) }
            JSONObject().put("deleted", store.delete(entityIds)).put("items", JSONArray(entityIds.distinct()))
                .also { commit(operationId, AlarmContract.DELETE_ALARM, fingerprint, it, actor) }
        }
        recoverPendingSchedules()
        notifyChanged()
        result
    }

    fun operation(operationId: String): JSONObject = store.operation(operationId)?.toJson()
        ?: JSONObject().put("operation_id", operationId).put("found", false)

    fun onTriggered(
        entityId: String, isSnooze: Boolean, now: Long = System.currentTimeMillis(),
        expectedVersion: Int? = null, expectedTrigger: Long? = null,
        elapsedNow: Long = android.os.SystemClock.elapsedRealtime(),
    ): AlarmRecord? = synchronized(store) {
        val record = store.get(entityId) ?: return@synchronized null
        if (record.alarmState != 1 ||
            (expectedVersion != null && record.resourceVersion != expectedVersion) ||
            (expectedTrigger != null && record.nextTriggerAt != expectedTrigger) ||
            (expectedVersion != null && record.nextTriggerIsSnooze != isSnooze)
        ) return@synchronized null
        val next = if (record.daysOfWakeType == 0) null else AlarmSchedulePolicy.nextTrigger(
            record.alarmTime, record.daysOfWakeType, record.daysOfWeek.toSet(), now + 1_000,
        )
        val updated = record.copy(
            alarmState = if (next == null) 0 else 1, nextTriggerAt = next, nextTriggerIsSnooze = false,
            alarmSnoozeUsed = if (isSnooze) record.alarmSnoozeUsed else 0,
            resourceVersion = record.resourceVersion + 1, updatedAt = now,
        )
        commitProjection { check(store.update(updated)); store.queueSchedule(updated) }
        ringingSessions.begin(entityId, updated.resourceVersion,
            (expectedTrigger ?: record.nextTriggerAt ?: now) + (record.alarmRingDuration * 60_000.0).toLong(),
            now, elapsedNow)
        recoverPendingSchedules()
        notifyChanged()
        record
    }

    fun ringingSession(entityId: String, sessionId: String? = null, now: Long = System.currentTimeMillis(),
        elapsedNow: Long = android.os.SystemClock.elapsedRealtime()): AlarmRingingSession? = synchronized(store) {
        val session = ringingSessions.active(entityId, sessionId, now, elapsedNow) ?: return@synchronized null
        if (store.get(entityId)?.resourceVersion != session.resourceVersion) {
            ringingSessions.end(entityId, session.id)
            return@synchronized null
        }
        session
    }

    fun endRingingSession(entityId: String, sessionId: String) = synchronized(store) {
        ringingSessions.end(entityId, sessionId)
    }

    fun snooze(entityId: String, sessionId: String, now: Long = System.currentTimeMillis(),
        elapsedNow: Long = android.os.SystemClock.elapsedRealtime()): AlarmRecord = synchronized(store) {
        check(ringingSession(entityId, sessionId, now, elapsedNow) != null) { "This alarm has already stopped ringing" }
        requireDeliveryAccess()
        val current = store.get(entityId) ?: throw IllegalArgumentException("alarm not found")
        require(current.alarmSnoozeTotal.toInt() > current.alarmSnoozeUsed) { "alarm has no snoozes remaining" }
        val updated = current.copy(
            alarmState = 1, alarmSnoozeUsed = current.alarmSnoozeUsed + 1,
            nextTriggerAt = now + (current.alarmSnoozeDuration * 60_000.0).toLong(), nextTriggerIsSnooze = true,
            deliveryOutcome = "", deliveryReason = "",
            resourceVersion = current.resourceVersion + 1, updatedAt = now,
        )
        commitProjection { check(store.update(updated)); store.queueSchedule(updated) }
        ringingSessions.end(entityId, sessionId)
        recoverPendingSchedules()
        notifyChanged()
        checkNotNull(store.get(entityId))
    }

    fun dismissRinging(entityId: String, sessionId: String, now: Long = System.currentTimeMillis(),
        elapsedNow: Long = android.os.SystemClock.elapsedRealtime()) = synchronized(store) {
        check(ringingSession(entityId, sessionId, now, elapsedNow) != null) { "This alarm has already stopped ringing" }
        val current = store.get(entityId) ?: return@synchronized
        if (current.alarmSnoozeUsed != 0) {
            val updated = current.copy(alarmSnoozeUsed = 0, resourceVersion = current.resourceVersion + 1,
                updatedAt = System.currentTimeMillis())
            commitProjection { check(store.update(updated)); store.queueSchedule(updated) }
            recoverPendingSchedules()
            notifyChanged()
        }
        ringingSessions.end(entityId, sessionId)
    }

    /** Retry the last committed desired projection; repeating AlarmManager.set is idempotent by entity ID. */
    fun recoverPendingSchedules(): JSONObject = synchronized(store) {
        val scheduled = JSONArray()
        val errors = JSONArray()
        val pending = store.pendingSchedules()
        pending.forEach { request ->
            runCatching {
                var effectiveRequest = request
                if (request.cancel) scheduler.cancel(request.entityId) else {
                    val record = checkNotNull(store.get(request.entityId)) { "alarm schedule has no entity" }
                    check(record.resourceVersion == request.resourceVersion) { "stale alarm schedule request" }
                    val recovered = AlarmRecoveryPolicy.recover(record, System.currentTimeMillis())
                    if (recovered != record) {
                        commitProjection { check(store.update(recovered)); store.queueSchedule(recovered) }
                        effectiveRequest = store.pendingSchedules().single { it.entityId == record.entityId }
                    }
                    if (recovered.alarmState == 1) {
                        scheduler.project(recovered, checkNotNull(recovered.nextTriggerAt), recovered.nextTriggerIsSnooze)
                    } else scheduler.cancel(recovered.entityId)
                }
                store.acknowledgeSchedule(effectiveRequest)
                scheduled.put(request.entityId)
            }.onFailure { error ->
                val message = error.message ?: error.javaClass.simpleName
                store.pendingSchedules().firstOrNull { it.entityId == request.entityId }
                    ?.let { store.failSchedule(it, message) }
                errors.put(JSONObject().put("entityId", request.entityId).put("error", message))
            }
        }
        if (pending.isNotEmpty()) notifyChanged()
        JSONObject().put("scheduled", scheduled).put("errors", errors).put("pending", store.pendingSchedules().size)
    }

    fun rescheduleAll(): JSONObject = synchronized(store) {
        val now = System.currentTimeMillis()
        commitProjection {
            store.list().forEach { record ->
                val recovered = AlarmRecoveryPolicy.recover(record, now)
                val next = when {
                    recovered.alarmState != 1 -> null
                    recovered.nextTriggerIsSnooze || recovered.daysOfWakeType == 0 -> recovered.nextTriggerAt
                    else -> AlarmSchedulePolicy.nextTrigger(recovered.alarmTime, recovered.daysOfWakeType,
                        recovered.daysOfWeek.toSet(), now)
                }
                val updated = recovered.copy(nextTriggerAt = next, updatedAt = now,
                    resourceVersion = if (next != recovered.nextTriggerAt) recovered.resourceVersion + 1 else recovered.resourceVersion)
                check(store.update(updated)); store.queueSchedule(updated)
            }
        }
        recoverPendingSchedules().also { notifyChanged() }
    }

    fun reset() = synchronized(store) {
        val ids = (store.list().map { it.entityId } + store.pendingSchedules().map { it.entityId }).distinct()
        commitProjection {
            store.clear()
            ids.forEach { store.queueCancel(it) }
        }
        recoverPendingSchedules()
        notifyChanged()
    }

    fun readback(): JSONObject = synchronized(store) {
        val records = store.list()
        JSONObject().put("count", records.size).put("alarms", JSONArray(records.map(AlarmRecord::toJson)))
            .put("canScheduleExactAlarms", scheduler.canScheduleExactAlarms())
            .put("pendingSchedules", JSONArray(store.pendingSchedules().map { it.toJson() }))
    }

    fun newUiOperationId(prefix: String): String = "ui_${prefix}_${UUID.randomUUID()}"

    private fun replay(operationId: String, expectedFingerprint: String): JSONObject? {
        require(operationId.isNotBlank() && operationId.length <= 200) { "operation_id must contain 1..200 characters" }
        val prior = store.operation(operationId) ?: return null
        require(prior.fingerprint == expectedFingerprint) { "operation id was reused with different arguments" }
        return JSONObject(prior.resultJson)
    }

    private fun <T> commitProjection(block: () -> T): T {
        check(Thread.holdsLock(store)) { "alarm projection commit requires the shared recovery lock" }
        AlarmRecoveryService.ensureRetry(appContext)
        return store.transaction(block)
    }

    private fun commit(operationId: String, operationType: String, fingerprint: String, result: JSONObject, actor: String) {
        store.putOperation(AlarmOperation(operationId, operationType, fingerprint, result.toString(), actor.take(200), System.currentTimeMillis()))
    }

    private fun requireDeliveryAccess() {
        val notifications = appContext.getSystemService(NotificationManager::class.java)
        if (appContext.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED ||
            !notifications.areNotificationsEnabled()
        ) {
            throw AlarmCapabilityException(
                AlarmContractError.USER_ACTION_REQUIRED,
                "POST_NOTIFICATIONS_PERMISSION_REQUIRED",
                "Allow OS Alarm notifications and retry",
            )
        }
        if (!scheduler.canScheduleExactAlarms()) {
            throw AlarmCapabilityException(
                AlarmContractError.USER_ACTION_REQUIRED,
                "EXACT_ALARM_ACCESS_REQUIRED",
                "Allow exact alarms for OS Alarm and retry",
            )
        }
    }

    private fun parseStrictTime(value: String): Long = runCatching {
        LocalDateTime.parse(value, COMPACT_TIME).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    }.getOrElse { throw IllegalArgumentException("invalid alarmTime '$value'; expected YYYYMMDD hhmmss") }

    private fun parseFlexibleTime(value: String): Long {
        value.toLongOrNull()?.let { return it }
        return runCatching { parseStrictTime(value) }
            .recoverCatching {
                LocalDateTime.parse(value, HYPHEN_TIME).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            }
            .getOrElse { throw IllegalArgumentException("invalid time '$value'") }
    }

    private fun parseDays(raw: Any?): List<Int> {
        val array = when (raw) {
            null, JSONObject.NULL -> JSONArray()
            is JSONArray -> raw
            is String -> runCatching { JSONArray(raw) }.getOrElse { throw IllegalArgumentException("daysOfWeek must be an array") }
            else -> throw IllegalArgumentException("daysOfWeek must be an array")
        }
        return List(array.length()) { index ->
            val value = array.get(index).toString().toIntOrNull()
                ?: throw IllegalArgumentException("daysOfWeek values must be ISO integers")
            require(value in 1..7) { "daysOfWeek values must use ISO 1..7" }
            value
        }.distinct().sorted()
    }

    private fun safeDuration(value: Double, name: String, minimum: Double, maximum: Double): Double {
        require(value.isFinite() && value in minimum..maximum) { "$name is out of range" }
        return value
    }

    private fun fingerprint(method: String, arguments: JSONObject): String {
        val canonical = canonical(arguments)
        return MessageDigest.getInstance("SHA-256")
            .digest("$method\u0000$canonical".toByteArray())
            .joinToString("") { "%02x".format(it) }
    }

    private fun canonical(value: Any?): String = when (value) {
        null, JSONObject.NULL -> "null"
        is JSONObject -> value.keys().asSequence().toList().sorted()
            .joinToString(prefix = "{", postfix = "}") { key -> JSONObject.quote(key) + ":" + canonical(value.get(key)) }
        is JSONArray -> (0 until value.length()).joinToString(prefix = "[", postfix = "]") { canonical(value.get(it)) }
        is String -> JSONObject.quote(value)
        is Number, is Boolean -> value.toString()
        else -> JSONObject.quote(value.toString())
    }

    private fun notifyChanged() = appContext.contentResolver.notifyChange(AlarmContract.STATE_URI, null)

    companion object {
        private val COMPACT_TIME = DateTimeFormatter.ofPattern("uuuuMMdd HHmmss").withResolverStyle(ResolverStyle.STRICT)
        private val HYPHEN_TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss").withResolverStyle(ResolverStyle.STRICT)
    }
}
