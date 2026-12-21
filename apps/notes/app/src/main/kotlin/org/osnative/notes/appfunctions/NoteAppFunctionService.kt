package org.osnative.notes.appfunctions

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
import org.osnative.notes.domain.NoteDomainService

/** Typed API 37 AppFunctions backed by the same canonical domain as the UI and binding. */
class NoteAppFunctionService : AppFunctionService() {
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
                    CREATE -> noteDocument(create(request, callingPackage))
                    SEARCH -> searchDocument(request.parameters)
                    APPEND -> noteDocument(append(request, callingPackage))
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
        val arguments = JSONObject()
            .put("title", parameters.requiredString("title", 500))
            .put("content", parameters.requiredStringAllowEmpty("content", 64_000))
        parameters.optionalStrings("tags", 20, 40)?.let { arguments.put("tags", JSONArray(it)) }
        parameters.optionalBoolean("pinned")?.let { arguments.put("pinned", it) }
        return domain().create(arguments, actionId(request), "appfunction:$actor")
    }

    private fun append(request: ExecuteAppFunctionRequest, actor: String): JSONObject {
        val parameters = request.parameters
        val arguments = JSONObject()
            .put("entityId", parameters.requiredString("entityId", 200))
            .put("text", parameters.requiredStringAllowEmpty("text", 64_000))
        return domain().append(arguments, actionId(request), "appfunction:$actor")
            ?: throw FunctionError(AppFunctionException.ERROR_INVALID_ARGUMENT, "note not found")
    }

    private fun searchDocument(parameters: GenericDocument): GenericDocument {
        val result = domain().search(JSONObject().put("query", parameters.requiredStringAllowEmpty("query", 2_000)))
        val notes = result?.getJSONArray("items")?.let { items ->
            Array(items.length()) { index -> noteDocument(items.getJSONObject(index)) }
        }.orEmpty()
        return GenericDocument.Builder<GenericDocument.Builder<*>>(
            "osnative", "notes-search", "osnative.notes.SearchResult",
        )
            .setPropertyLong("count", notes.size.toLong())
            .setPropertyDocument("notes", *notes)
            .build()
    }

    private fun operationDocument(parameters: GenericDocument): GenericDocument {
        val id = parameters.requiredString("operationId", 200)
        val value = domain().operation(id)
        return GenericDocument.Builder<GenericDocument.Builder<*>>(
            "osnative", "notes-operation", "osnative.notes.OperationResult",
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

    private fun noteDocument(value: JSONObject): GenericDocument {
        val tags = value.getJSONArray("tags")
        return GenericDocument.Builder<GenericDocument.Builder<*>>(
            "osnative", "note-" + value.getString("entityId"), "osnative.notes.Note",
        )
            .setPropertyString("entityId", value.getString("entityId"))
            .setPropertyString("title", value.getString("title"))
            .setPropertyString("content", value.getString("content"))
            .setPropertyString("tags", *Array(tags.length()) { tags.getString(it) })
            .setPropertyBoolean("pinned", value.getBoolean("pinned"))
            .setPropertyLong("createdDate", value.getLong("createdDate"))
            .setPropertyLong("modifiedDate", value.getLong("modifiedDate"))
            .setPropertyLong("resourceVersion", value.getLong("resourceVersion"))
            .build()
    }

    private fun actionId(request: ExecuteAppFunctionRequest): String =
        request.extras.getString(EXTRA_ACTION_ID)
            ?.takeIf { it.matches(Regex("[A-Za-z0-9_.:-]{8,200}")) }
            ?: throw FunctionError(AppFunctionException.ERROR_INVALID_ARGUMENT, "missing OS-native action id")

    private fun domain() = NoteDomainService(applicationContext)

    private fun GenericDocument.requiredString(name: String, maximum: Int): String =
        requiredStringAllowEmpty(name, maximum).also { require(it.isNotBlank()) { "$name must not be blank" } }

    private fun GenericDocument.requiredStringAllowEmpty(name: String, maximum: Int): String {
        require(name in propertyNames) { "missing $name" }
        return getPropertyString(name).orEmpty().also { require(it.length <= maximum) { "$name is too long" } }
    }

    private fun GenericDocument.optionalStrings(name: String, maximumCount: Int, maximumLength: Int): List<String>? =
        if (name !in propertyNames) null else getPropertyStringArray(name).orEmpty().toList().also { values ->
            require(values.size <= maximumCount && values.all { it.length <= maximumLength }) { "$name is invalid" }
        }

    private fun GenericDocument.optionalBoolean(name: String): Boolean? = if (name in propertyNames) {
        require(getProperty(name) is BooleanArray) { "$name must be a boolean" }
        getPropertyBoolean(name)
    } else null

    private fun appError(code: Int, message: String) = AppFunctionException(code, message.take(1_000))
    private class FunctionError(val code: Int, message: String) : Exception(message)

    companion object {
        private const val CREATE = "osnative.notes.create.v1"
        private const val SEARCH = "osnative.notes.search.v1"
        private const val APPEND = "osnative.notes.append.v1"
        private const val GET_OPERATION = "osnative.notes.get_operation.v1"
        private const val EXTRA_ACTION_ID = "osnative.action_id"
    }
}
