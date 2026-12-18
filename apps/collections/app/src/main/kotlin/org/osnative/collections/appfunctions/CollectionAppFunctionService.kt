package org.osnative.collections.appfunctions

import android.app.appfunctions.AppFunctionException
import android.app.appfunctions.AppFunctionService
import android.app.appfunctions.ExecuteAppFunctionRequest
import android.app.appfunctions.ExecuteAppFunctionResponse
import android.app.appsearch.GenericDocument
import android.content.pm.SigningInfo
import android.os.CancellationSignal
import android.os.OutcomeReceiver
import org.json.JSONObject
import org.osnative.collections.domain.CollectionDomainService

/** Typed API 37 AppFunctions backed by the same canonical domain as the UI and binding. */
class CollectionAppFunctionService : AppFunctionService() {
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
                    ADD -> collectionDocument(add(request, callingPackage))
                    QUERY -> queryDocument(request.parameters)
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

    private fun add(request: ExecuteAppFunctionRequest, actor: String): JSONObject {
        val parameters = request.parameters
        val arguments = JSONObject().put("dataType", parameters.requiredString("dataType", 40))
        listOf("content" to 32_000, "uri" to 4_000, "sourceAppBundleName" to 300, "title" to 500).forEach { pair ->
            parameters.optionalString(pair.first, pair.second)?.let { arguments.put(pair.first, it) }
        }
        val response = domain().add(arguments, actionId(request), "appfunction:$actor")
        return response.getJSONObject("result").getJSONObject("item")
    }

    private fun delete(request: ExecuteAppFunctionRequest, actor: String): JSONObject {
        val ids = request.parameters.requiredStrings("itemIds", 100, 200)
        return domain().delete(ids, actionId(request), "appfunction:$actor")
            ?: throw FunctionError(AppFunctionException.ERROR_INVALID_ARGUMENT, "collection not found")
    }

    private fun queryDocument(parameters: GenericDocument): GenericDocument {
        val arguments = JSONObject()
        parameters.optionalString("queryAll", 10)?.let { arguments.put("queryAll", it) }
        parameters.optionalString("query", 2_000)?.let { arguments.put("query", it) }
        val result = domain().query(arguments)
        val items = result?.getJSONArray("items")?.let { values ->
            Array(values.length()) { index -> collectionDocument(values.getJSONObject(index)) }
        }.orEmpty()
        return GenericDocument.Builder<GenericDocument.Builder<*>>(
            "osnative", "collections-query", "osnative.collections.QueryResult",
        )
            .setPropertyLong("count", items.size.toLong())
            .setPropertyDocument("items", *items)
            .build()
    }

    private fun deleteDocument(value: JSONObject): GenericDocument {
        val result = value.getJSONObject("result")
        val ids = result.getJSONArray("itemIds")
        return GenericDocument.Builder<GenericDocument.Builder<*>>(
            "osnative", "collections-delete", "osnative.collections.DeleteResult",
        )
            .setPropertyLong("deleted", result.getLong("succNum"))
            .setPropertyString("itemIds", *Array(ids.length()) { ids.getString(it) })
            .build()
    }

    private fun operationDocument(parameters: GenericDocument): GenericDocument {
        val id = parameters.requiredString("operationId", 200)
        val value = domain().operation(id)
        return GenericDocument.Builder<GenericDocument.Builder<*>>(
            "osnative", "collections-operation", "osnative.collections.OperationResult",
        )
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

    private fun collectionDocument(value: JSONObject): GenericDocument =
        GenericDocument.Builder<GenericDocument.Builder<*>>(
            "osnative", "collection-" + value.getString("itemId"), "osnative.collections.Collection",
        )
            .setPropertyString("itemId", value.getString("itemId"))
            .setPropertyString("dataType", value.getString("dataType"))
            .setPropertyString("content", value.optString("content"))
            .setPropertyString("uri", value.optString("uri"))
            .setPropertyString("title", value.optString("title"))
            .setPropertyString("linkUrl", value.optString("linkUrl"))
            .setPropertyString("sourceAppBundleName", value.optString("sourceAppBundleName"))
            .setPropertyLong("createdAt", value.getLong("createdAt"))
            .setPropertyLong("updatedAt", value.getLong("updatedAt"))
            .setPropertyLong("resourceVersion", value.getLong("resourceVersion"))
            .build()

    private fun actionId(request: ExecuteAppFunctionRequest): String =
        request.extras.getString(EXTRA_ACTION_ID)
            ?.takeIf { it.matches(Regex("[A-Za-z0-9_.:-]{8,200}")) }
            ?: throw FunctionError(AppFunctionException.ERROR_INVALID_ARGUMENT, "missing OS-native action id")

    private fun domain() = CollectionDomainService(applicationContext)

    private fun GenericDocument.requiredString(name: String, maximum: Int): String {
        require(name in propertyNames) { "missing $name" }
        return getPropertyString(name).orEmpty().trim().also {
            require(it.isNotEmpty() && it.length <= maximum) { "$name is invalid" }
        }
    }

    private fun GenericDocument.optionalString(name: String, maximum: Int): String? =
        if (name !in propertyNames) null else getPropertyString(name).orEmpty().also {
            require(it.length <= maximum) { "$name is too long" }
        }

    private fun GenericDocument.requiredStrings(name: String, maximumCount: Int, maximumLength: Int): List<String> {
        require(name in propertyNames) { "missing $name" }
        return getPropertyStringArray(name).orEmpty().toList().map(String::trim).also { values ->
            require(values.isNotEmpty() && values.size <= maximumCount && values.all { it.isNotEmpty() && it.length <= maximumLength }) {
                "$name is invalid"
            }
        }
    }

    private fun appError(code: Int, message: String) = AppFunctionException(code, message.take(1_000))
    private class FunctionError(val code: Int, message: String) : Exception(message)

    companion object {
        private const val ADD = "osnative.collections.add.v1"
        private const val QUERY = "osnative.collections.query.v1"
        private const val DELETE = "osnative.collections.delete.v1"
        private const val GET_OPERATION = "osnative.collections.get_operation.v1"
        private const val EXTRA_ACTION_ID = "osnative.action_id"
    }
}
