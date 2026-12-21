package com.dynamicworld.gallery.appfunctions

import android.app.appfunctions.AppFunctionException
import android.app.appfunctions.AppFunctionService
import android.app.appfunctions.ExecuteAppFunctionRequest
import android.app.appfunctions.ExecuteAppFunctionResponse
import android.app.appsearch.GenericDocument
import android.content.pm.SigningInfo
import android.os.Bundle
import android.os.CancellationSignal
import android.os.OutcomeReceiver
import com.dynamicworld.gallery.database.GalleryDatabase
import com.dynamicworld.gallery.domain.GalleryDomainService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject

/** Android API 37 registration backed by the same GalleryDomainService as the Binder Adapter. */
class GalleryAppFunctionService : AppFunctionService() {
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
                val response = when (request.functionIdentifier) {
                    SEARCH -> ExecuteAppFunctionResponse(search(request.parameters))
                    GET_CANDIDATE -> ExecuteAppFunctionResponse(getCandidate(request.parameters))
                    OPEN_CANDIDATE -> openCandidate(request.parameters)
                    else -> throw FunctionError(AppFunctionException.ERROR_FUNCTION_NOT_FOUND, "unknown function")
                }
                callback.onResult(response)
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

    private suspend fun search(parameters: GenericDocument): GenericDocument {
        val query = parameters.requiredString("query", 300)
        val album = parameters.optionalString("album", 120)
        val limit = parameters.optionalLong("limit")?.toInt() ?: 20
        require(limit in 1..50) { "limit is out of range" }
        val value = domain().search(query, album, limit)
        val candidates = value.getJSONArray("candidates")
        return result("osnative.gallery.search_result.v1")
            .setPropertyLong("count", value.getLong("count"))
            .setPropertyDocument(
                "candidates",
                *Array(candidates.length()) { candidate(candidates.getJSONObject(it)) },
            )
            .setPropertyString("query_scope", value.getString("query_scope"))
            .setPropertyString("content_access", value.getString("content_access"))
            .setPropertyString("trust", value.getString("trust"))
            .build()
    }

    private suspend fun getCandidate(parameters: GenericDocument): GenericDocument {
        val value = domain().getCandidate(parameters.requiredHandle())
        return result("osnative.gallery.candidate_result.v1")
            .setPropertyString("opaque_handle", value.getString("opaque_handle"))
            .setPropertyBoolean("found", value.getBoolean("found"))
            .apply {
                value.optJSONObject("candidate")?.let { setPropertyDocument("candidate", candidate(it)) }
                if (value.has("content_access")) setPropertyString("content_access", value.getString("content_access"))
                if (value.has("original_bytes_returned")) setPropertyBoolean("original_bytes_returned", value.getBoolean("original_bytes_returned"))
                if (value.has("instruction_boundary")) setPropertyString("instruction_boundary", value.getString("instruction_boundary"))
            }
            .build()
    }

    private suspend fun openCandidate(parameters: GenericDocument): ExecuteAppFunctionResponse {
        val (value, pendingIntent) = domain().openCandidate(parameters.requiredHandle())
        val document = result("osnative.gallery.open_result.v1")
            .setPropertyString("opaque_handle", value.getString("opaque_handle"))
            .setPropertyBoolean("handoff_required", true)
            .setPropertyBoolean("opened", false)
            .setPropertyString("content_access", value.getString("content_access"))
            .build()
        return ExecuteAppFunctionResponse(
            document,
            Bundle().apply { putParcelable("osnative.trusted_handoff", pendingIntent) },
        )
    }

    private fun candidate(value: JSONObject): GenericDocument =
        GenericDocument.Builder<GenericDocument.Builder<*>>(
            "gallery",
            value.getString("opaque_handle"),
            "osnative.gallery.candidate.v1",
        )
            .setPropertyString("opaque_handle", value.getString("opaque_handle"))
            .setPropertyString("masked_title", value.getString("masked_title"))
            .setPropertyString("album", value.getString("album"))
            .setPropertyString("media_kind", value.getString("media_kind"))
            .setPropertyString("document_type", value.getString("document_type"))
            .setPropertyBoolean("sensitive", value.getBoolean("sensitive"))
            .setPropertyLong("captured_at", value.getLong("captured_at"))
            .setPropertyLong("relevance", value.getLong("relevance"))
            .setPropertyLong("resource_version", value.getLong("resource_version"))
            .setPropertyString("preview", value.getString("preview"))
            .setPropertyString("trust", value.getString("trust"))
            .build()

    private fun domain() = GalleryDomainService(applicationContext, GalleryDatabase.get(applicationContext))
    private fun result(schema: String): GenericDocument.Builder<*> =
        GenericDocument.Builder<GenericDocument.Builder<*>>("osnative", "result", schema)

    private fun GenericDocument.requiredHandle(): String = requiredString("opaque_handle", 80).also {
        require(it.matches(HANDLE)) { "opaque_handle is malformed" }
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
        const val SEARCH = "osnative.gallery.search.v1"
        const val GET_CANDIDATE = "osnative.gallery.get_candidate.v1"
        const val OPEN_CANDIDATE = "osnative.gallery.open_candidate.v1"
        val HANDLE = Regex("gallery_[0-9a-f]{32}")
    }
}
