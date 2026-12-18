package com.dynamicworld.email.appfunctions

import android.app.appfunctions.AppFunctionException
import android.app.appfunctions.AppFunctionService
import android.app.appfunctions.ExecuteAppFunctionRequest
import android.app.appfunctions.ExecuteAppFunctionResponse
import android.content.Intent
import android.content.pm.SigningInfo
import android.net.Uri
import android.os.CancellationSignal
import android.os.OutcomeReceiver
import android.util.Base64
import com.dynamicworld.email.domain.EmailRepository
import kotlinx.coroutines.*
import org.json.JSONObject

/** Independent Email capability transport; no OS-native runtime or GUI bridge dependency. */
class EmailAppFunctionService : AppFunctionService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val codec by lazy { EmailAppFunctionCodec(JSONObject(assets.open("email_function_contract.json").bufferedReader().use { it.readText() })) }
    override fun onExecuteFunction(request: ExecuteAppFunctionRequest, callingPackage: String, callingPackageSigningInfo: SigningInfo,
        cancellationSignal: CancellationSignal, callback: OutcomeReceiver<ExecuteAppFunctionResponse, AppFunctionException>) {
        if (cancellationSignal.isCanceled) { callback.onError(AppFunctionException(AppFunctionException.ERROR_CANCELLED, "Cancelled before dispatch")); return }
        scope.launch {
            try {
                val function = codec.function(request.functionIdentifier)
                    ?: throw DispatchFailure(AppFunctionException.ERROR_FUNCTION_NOT_FOUND, "Unknown Email function")
                val args = codec.parameters(request.parameters, function.getJSONObject("inputSchema"))
                val attachments = args.optJSONArray("attachments")
                var bytes = 0L
                if (attachments != null) for (index in 0 until attachments.length()) {
                    val encoded = attachments.getJSONObject(index).getString("content")
                    require(encoded.length <= 350_000) { "Attachment input exceeds 256 KiB; import an authorized content URI" }
                    bytes += Base64.decode(encoded, Base64.DEFAULT).size
                    require(bytes <= 256 * 1024) { "Attachment input exceeds 256 KiB; import an authorized content URI" }
                }
                if (cancellationSignal.isCanceled) throw DispatchFailure(AppFunctionException.ERROR_CANCELLED, "Cancelled before execution")
                val result = EmailRepository.get(applicationContext).execute(request.functionIdentifier, args, "appfunction:$callingPackage")
                if (result.has("error") || !result.optBoolean("ok", true)) {
                    val error = result.optJSONObject("error") ?: JSONObject()
                    throw DispatchFailure(AppFunctionException.ERROR_INVALID_ARGUMENT, "${error.optString("code")}: ${error.optString("message")}")
                }
                if (request.functionIdentifier == "get_attachment") {
                    val uri = Uri.parse(result.getString("contentUri"))
                    require(uri.authority == "com.dynamicworld.email.attachments") { "Invalid attachment result URI" }
                    grantUriPermission(callingPackage, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                val encoded = try { codec.result(result, function.getJSONObject("outputSchema"), request.functionIdentifier) }
                    catch (failure: IllegalArgumentException) { throw DispatchFailure(AppFunctionException.ERROR_APP_UNKNOWN_ERROR, "Email result does not match its published contract: ${failure.message}") }
                callback.onResult(ExecuteAppFunctionResponse(encoded))
            } catch (failure: DispatchFailure) { callback.onError(AppFunctionException(failure.code, failure.message.orEmpty().take(1_000))) }
            catch (failure: IllegalArgumentException) { callback.onError(AppFunctionException(AppFunctionException.ERROR_INVALID_ARGUMENT, failure.message.orEmpty().take(1_000))) }
            catch (failure: Exception) { callback.onError(AppFunctionException(AppFunctionException.ERROR_APP_UNKNOWN_ERROR, failure.message.orEmpty().take(1_000))) }
        }
    }
    override fun onDestroy() { scope.cancel(); super.onDestroy() }
    private class DispatchFailure(val code: Int, message: String) : Exception(message)
}
