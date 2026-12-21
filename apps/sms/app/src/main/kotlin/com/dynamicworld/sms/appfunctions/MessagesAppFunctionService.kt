package com.dynamicworld.sms.appfunctions

import android.app.appfunctions.AppFunctionException
import android.app.appfunctions.AppFunctionService
import android.app.appfunctions.ExecuteAppFunctionRequest
import android.app.appfunctions.ExecuteAppFunctionResponse
import android.app.appsearch.GenericDocument
import android.content.pm.SigningInfo
import android.os.CancellationSignal
import android.os.OutcomeReceiver
import com.dynamicworld.sms.database.SmsDatabase
import com.dynamicworld.sms.domain.MessagingDomainService
import com.dynamicworld.sms.domain.SendMessageRequest
import com.dynamicworld.systemstate.AndroidSystemStateProbe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/** API 37 AppFunctions transport over the canonical MessagingDomainService. */
class MessagesAppFunctionService : AppFunctionService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onExecuteFunction(
        request: ExecuteAppFunctionRequest,
        callingPackage: String,
        callingPackageSigningInfo: SigningInfo,
        cancellationSignal: CancellationSignal,
        callback: OutcomeReceiver<ExecuteAppFunctionResponse, AppFunctionException>,
    ) {
        if (cancellationSignal.isCanceled) {
            callback.onError(error(AppFunctionException.ERROR_CANCELLED, "cancelled before dispatch"))
            return
        }
        scope.launch {
            try {
                val value = when (request.functionIdentifier) {
                    SEARCH -> search(request.parameters)
                    DRAFT -> domain().draftMessage(messageRequest(request.parameters))
                    SEND -> send(request, cancellationSignal)
                    GET_OPERATION -> domain().operation(request.parameters.requiredString("operation_id", 100))
                    else -> throw FunctionError(AppFunctionException.ERROR_FUNCTION_NOT_FOUND, "unknown function")
                }
                callback.onResult(ExecuteAppFunctionResponse(document(value, "osnative.messages.result.v1")))
            } catch (failure: FunctionError) {
                callback.onError(error(failure.code, failure.message.orEmpty()))
            } catch (failure: IllegalArgumentException) {
                callback.onError(error(AppFunctionException.ERROR_INVALID_ARGUMENT, failure.message.orEmpty()))
            } catch (failure: Exception) {
                callback.onError(error(AppFunctionException.ERROR_APP_UNKNOWN_ERROR, failure.message ?: "provider failure"))
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun search(parameters: GenericDocument): JSONObject {
        val limit = parameters.optionalLong("limit")?.toInt() ?: 20
        return domain().searchMessages(
            parameters.optionalString("query", 500),
            parameters.optionalString("thread_id", 200),
            parameters.optionalString("address", 200),
            limit,
        )
    }

    private suspend fun send(request: ExecuteAppFunctionRequest, cancellation: CancellationSignal): JSONObject {
        val actionId = request.extras.getString(EXTRA_ACTION_ID)
            ?.takeIf(ACTION_ID::matches)
            ?: throw FunctionError(AppFunctionException.ERROR_INVALID_ARGUMENT, "missing OS-native action id")
        if (cancellation.isCanceled) throw FunctionError(AppFunctionException.ERROR_CANCELLED, "cancelled before mutation")
        val receipt = domain().sendMessage(
            messageRequest(request.parameters),
            operationId = actionId,
            actor = "android_appfunctions",
        )
        if (receipt.status == "rejected") {
            throw FunctionError(
                AppFunctionException.ERROR_INVALID_ARGUMENT,
                receipt.error.ifBlank { receipt.failureReason.ifBlank { "send rejected" } },
            )
        }
        return domain().receiptJson(receipt)
    }

    private fun messageRequest(parameters: GenericDocument) = SendMessageRequest(
        address = parameters.requiredString("address", 200),
        body = parameters.requiredString("body", 4_000),
        threadId = parameters.optionalString("thread_id", 200),
        entityReference = parameters.optionalString("entity_reference", 200),
    )

    private fun domain() = MessagingDomainService(applicationContext, SmsDatabase.getDatabase(applicationContext))

    private fun document(value: JSONObject, schema: String, id: String = "result", depth: Int = 0): GenericDocument {
        require(depth <= 6) { "result nesting is too deep" }
        val builder = GenericDocument.Builder<GenericDocument.Builder<*>>("osnative", id.take(200), schema.take(200))
        value.keys().forEach { name ->
            when (val item = value.get(name)) {
                JSONObject.NULL -> Unit
                is String -> builder.setPropertyString(name, item.take(16_000))
                is Boolean -> builder.setPropertyBoolean(name, item)
                is Byte, is Short, is Int, is Long -> builder.setPropertyLong(name, (item as Number).toLong())
                is Number -> builder.setPropertyDouble(name, item.toDouble())
                is JSONObject -> builder.setPropertyDocument(name, document(item, "$schema.$name", "$id-$name", depth + 1))
                is JSONArray -> setArray(builder, name, item, schema, id, depth)
                else -> throw IllegalArgumentException("unsupported result property $name")
            }
        }
        return builder.build()
    }

    private fun setArray(
        builder: GenericDocument.Builder<*>,
        name: String,
        values: JSONArray,
        schema: String,
        id: String,
        depth: Int,
    ) {
        if (values.length() == 0) return
        when (values.get(0)) {
            is String -> builder.setPropertyString(name, *Array(values.length()) { values.getString(it).take(16_000) })
            is Boolean -> builder.setPropertyBoolean(name, *BooleanArray(values.length()) { values.getBoolean(it) })
            is Byte, is Short, is Int, is Long -> builder.setPropertyLong(name, *LongArray(values.length()) { values.getLong(it) })
            is Number -> builder.setPropertyDouble(name, *DoubleArray(values.length()) { values.getDouble(it) })
            is JSONObject -> builder.setPropertyDocument(
                name,
                *Array(values.length()) { document(values.getJSONObject(it), "$schema.$name", "$id-$name-$it", depth + 1) },
            )
            else -> throw IllegalArgumentException("unsupported result array $name")
        }
    }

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

    private fun error(code: Int, message: String) = AppFunctionException(code, message.take(1_000))
    private class FunctionError(val code: Int, message: String) : Exception(message)

    private companion object {
        const val SEARCH = "osnative.messages.search.v1"
        const val DRAFT = "osnative.messages.draft.v1"
        const val SEND = "osnative.messages.send.v1"
        const val GET_OPERATION = "osnative.messages.get_operation.v1"
        const val EXTRA_ACTION_ID = "osnative.action_id"
        val ACTION_ID = Regex("action-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    }
}
