package org.osnative.alarm.appfunctions

import android.app.appfunctions.AppFunctionException
import android.app.appfunctions.AppFunctionService
import android.app.appfunctions.ExecuteAppFunctionRequest
import android.app.appfunctions.ExecuteAppFunctionResponse
import android.app.appsearch.GenericDocument
import android.content.pm.SigningInfo
import android.os.CancellationSignal
import android.os.OutcomeReceiver
import org.json.JSONArray
import org.json.JSONObject
import org.osnative.alarm.domain.AlarmDomainService

/** Typed API 37 AppFunctions over the same AlarmDomainService used by the UI and OS binding. */
class AlarmAppFunctionService : AppFunctionService() {
    override fun onExecuteFunction(
        request: ExecuteAppFunctionRequest,
        callingPackage: String,
        callingPackageSigningInfo: SigningInfo,
        cancellationSignal: CancellationSignal,
        callback: OutcomeReceiver<ExecuteAppFunctionResponse, AppFunctionException>,
    ) {
        if (cancellationSignal.isCanceled) {
            callback.onError(appError(AppFunctionException.ERROR_CANCELLED, "cancelled before dispatch"))
            return
        }
        Thread {
            try {
                val result = when (request.functionIdentifier) {
                    CREATE -> alarmDocument(create(request, callingPackage))
                    SEARCH -> searchDocument(request.parameters)
                    MODIFY -> alarmDocument(modify(request, callingPackage))
                    DELETE -> deleteDocument(delete(request, callingPackage))
                    GET_OPERATION -> operationDocument(request.parameters)
                    else -> throw FunctionError(AppFunctionException.ERROR_FUNCTION_NOT_FOUND, "unknown function")
                }
                callback.onResult(ExecuteAppFunctionResponse(result))
            } catch (error: FunctionError) {
                callback.onError(appError(error.code, error.message.orEmpty()))
            } catch (error: IllegalArgumentException) {
                callback.onError(appError(AppFunctionException.ERROR_INVALID_ARGUMENT, error.message.orEmpty()))
            } catch (error: Exception) {
                callback.onError(appError(AppFunctionException.ERROR_APP_UNKNOWN_ERROR, error.message ?: error.javaClass.simpleName))
            }
        }.start()
    }

    private fun create(request: ExecuteAppFunctionRequest, actor: String): JSONObject {
        val parameters = request.parameters
        val arguments = JSONObject().put("alarmTime", parameters.requiredString("alarmTime", 32))
        copyOptionalAlarmFields(parameters, arguments)
        return domain().create(arguments, actionId(request), "appfunction:$actor")
    }

    private fun modify(request: ExecuteAppFunctionRequest, actor: String): JSONObject {
        val parameters = request.parameters
        val arguments = JSONObject().put("entityId", parameters.requiredString("entityId", 32))
        copyOptionalAlarmFields(parameters, arguments)
        return domain().modify(arguments, actionId(request), "appfunction:$actor")
            ?: throw FunctionError(AppFunctionException.ERROR_INVALID_ARGUMENT, "alarm not found")
    }

    private fun delete(request: ExecuteAppFunctionRequest, actor: String): JSONObject {
        val ids = request.parameters.requiredStringList("entityIds", 100)
        require(ids.all { it.matches(Regex("[0-9]{1,18}")) }) { "entityIds contains an invalid id" }
        return domain().delete(ids, actionId(request), "appfunction:$actor")
    }

    private fun searchDocument(parameters: GenericDocument): GenericDocument {
        val arguments = JSONObject()
        parameters.optionalString("rangeType", 20).takeIf(String::isNotBlank)?.let { arguments.put("rangeType", it) }
        parameters.optionalLong("alarmState")?.let { arguments.put("alarmState", it) }
        parameters.optionalLong("daysOfWakeType")?.let { arguments.put("daysOfWakeType", it) }
        parameters.optionalString("startTime", 32).takeIf(String::isNotBlank)?.let { arguments.put("startTime", it) }
        parameters.optionalString("endTime", 32).takeIf(String::isNotBlank)?.let { arguments.put("endTime", it) }
        val result = domain().search(arguments)
        val alarms = result?.getJSONArray("items")?.let { items ->
            Array(items.length()) { index -> alarmDocument(JSONObject(items.getString(index))) }
        }.orEmpty()
        return GenericDocument.Builder<GenericDocument.Builder<*>>("osnative", "alarm-search", "osnative.alarm.SearchResult")
            .setPropertyLong("count", alarms.size.toLong())
            .setPropertyDocument("alarms", *alarms)
            .build()
    }

    private fun operationDocument(parameters: GenericDocument): GenericDocument {
        val id = parameters.requiredString("operationId", 200)
        val value = domain().operation(id)
        return GenericDocument.Builder<GenericDocument.Builder<*>>("osnative", "alarm-operation", "osnative.alarm.OperationResult")
            .setPropertyString("operationId", id)
            .setPropertyBoolean("found", value.optBoolean("found"))
            .apply {
                value.optString("operation_type").takeIf(String::isNotBlank)?.let { setPropertyString("operationType", it) }
                value.optString("actor").takeIf(String::isNotBlank)?.let { setPropertyString("actor", it) }
                if (value.has("committed_at")) setPropertyLong("committedAt", value.getLong("committed_at"))
                value.optJSONObject("result")?.let { setPropertyString("resultJson", it.toString()) }
            }
            .build()
    }

    private fun copyOptionalAlarmFields(parameters: GenericDocument, output: JSONObject) {
        parameters.optionalString("alarmTitle", 300).takeIf { "alarmTitle" in parameters.propertyNames }
            ?.let { output.put("alarmTitle", it) }
        parameters.optionalLong("alarmState")?.let { output.put("alarmState", it) }
        parameters.optionalDouble("alarmSnoozeDuration")?.let { output.put("alarmSnoozeDuration", it) }
        parameters.optionalDouble("alarmSnoozeTotal")?.let { output.put("alarmSnoozeTotal", it) }
        parameters.optionalDouble("alarmRingDuration")?.let { output.put("alarmRingDuration", it) }
        parameters.optionalLong("daysOfWakeType")?.let { output.put("daysOfWakeType", it) }
        if ("daysOfWeek" in parameters.propertyNames) {
            output.put("daysOfWeek", JSONArray((parameters.getPropertyLongArray("daysOfWeek") ?: LongArray(0)).toList()))
        }
        parameters.optionalString("alarmTime", 32).takeIf { "alarmTime" in parameters.propertyNames && it.isNotBlank() }
            ?.let { output.put("alarmTime", it) }
    }

    private fun alarmDocument(value: JSONObject): GenericDocument =
        GenericDocument.Builder<GenericDocument.Builder<*>>(
            "osnative",
            "alarm-${value.getString("entityId")}",
            "osnative.alarm.Alarm",
        )
            .setPropertyString("entityId", value.getString("entityId"))
            .setPropertyLong("alarmTime", value.getLong("alarmTime"))
            .setPropertyString("alarmTitle", value.getString("alarmTitle"))
            .setPropertyLong("alarmState", value.getLong("alarmState"))
            .setPropertyDouble("alarmSnoozeDuration", value.getDouble("alarmSnoozeDuration"))
            .setPropertyDouble("alarmSnoozeTotal", value.getDouble("alarmSnoozeTotal"))
            .setPropertyDouble("alarmRingDuration", value.getDouble("alarmRingDuration"))
            .setPropertyLong("daysOfWakeType", value.getLong("daysOfWakeType"))
            .setPropertyLong("daysOfWeek", *LongArray(value.getJSONArray("daysOfWeek").length()) { value.getJSONArray("daysOfWeek").getLong(it) })
            .setPropertyLong("resourceVersion", value.getLong("resourceVersion"))
            .setPropertyString("schedulingStatus", value.optString("schedulingStatus", "unknown"))
            .setPropertyString("schedulingError", value.optString("schedulingError"))
            .setPropertyString("deliveryOutcome", value.optString("deliveryOutcome"))
            .setPropertyString("deliveryReason", value.optString("deliveryReason"))
            .apply { if (!value.isNull("nextTriggerAt")) setPropertyLong("nextTriggerAt", value.getLong("nextTriggerAt")) }
            .build()

    private fun deleteDocument(value: JSONObject): GenericDocument =
        GenericDocument.Builder<GenericDocument.Builder<*>>("osnative", "alarm-delete", "osnative.alarm.DeleteResult")
            .setPropertyLong("deleted", value.getLong("deleted"))
            .setPropertyString("entityIds", *Array(value.getJSONArray("items").length()) { value.getJSONArray("items").getString(it) })
            .build()

    private fun actionId(request: ExecuteAppFunctionRequest): String =
        request.extras.getString(EXTRA_ACTION_ID)
            ?.takeIf { it.matches(Regex("[A-Za-z0-9_.:-]{8,200}")) }
            ?: throw FunctionError(AppFunctionException.ERROR_INVALID_ARGUMENT, "missing OS-native action id")

    private fun domain() = AlarmDomainService(applicationContext)

    private fun GenericDocument.requiredString(name: String, maximum: Int): String {
        require(name in propertyNames) { "missing $name" }
        return getPropertyString(name).orEmpty().trim().also {
            require(it.isNotEmpty() && it.length <= maximum) { "$name is invalid" }
        }
    }

    private fun GenericDocument.optionalString(name: String, maximum: Int): String =
        if (name !in propertyNames) "" else getPropertyString(name).orEmpty().trim().also {
            require(it.length <= maximum) { "$name is too long" }
        }

    private fun GenericDocument.optionalLong(name: String): Long? = if (name in propertyNames) {
        require(getProperty(name) is LongArray) { "$name must be an integer" }
        getPropertyLong(name)
    } else null

    private fun GenericDocument.optionalDouble(name: String): Double? = if (name in propertyNames) {
        require(getProperty(name) is DoubleArray) { "$name must be a number" }
        getPropertyDouble(name)
    } else null

    private fun GenericDocument.requiredStringList(name: String, maximum: Int): List<String> {
        require(name in propertyNames) { "missing $name" }
        val values = getPropertyStringArray(name).orEmpty().toList().map(String::trim)
        require(values.isNotEmpty() && values.size <= maximum && values.all(String::isNotEmpty)) { "$name is invalid" }
        return values
    }

    private fun appError(code: Int, message: String) = AppFunctionException(code, message.take(1_000))
    private class FunctionError(val code: Int, message: String) : Exception(message)

    companion object {
        private const val CREATE = "osnative.alarm.create.v1"
        private const val SEARCH = "osnative.alarm.search.v1"
        private const val MODIFY = "osnative.alarm.modify.v1"
        private const val DELETE = "osnative.alarm.delete.v1"
        private const val GET_OPERATION = "osnative.alarm.get_operation.v1"
        private const val EXTRA_ACTION_ID = "osnative.action_id"
    }
}
