package org.osnative.agent.appfunctions

import android.app.appfunctions.AppFunctionException
import android.app.appfunctions.AppFunctionManager
import android.app.appfunctions.AppFunctionName
import android.app.appfunctions.ExecuteAppFunctionRequest
import android.app.appfunctions.ExecuteAppFunctionResponse
import android.app.appsearch.GenericDocument
import android.content.Context
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Looper
import android.os.OutcomeReceiver
import android.os.Process
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

object ShellAppFunctionBridge {
    @JvmStatic fun main(arguments: Array<String>) {
        val executor = Executors.newSingleThreadExecutor()
        try {
            require(Process.myUid() == 2000) { "AppFunction shell transport requires shell UID" }
            require(arguments.size == 1 && arguments[0].length <= 256 * 1024) { "invalid transport envelope" }
            val envelope = JSONObject(arguments[0])
            val actionId = envelope.getString("action_id")
            require(Regex("action-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}").matches(actionId)) { "invalid action id" }
            val sessionId = envelope.getString("session_id")
            require(sessionId.isNotBlank() && sessionId.length <= 200) { "invalid session id" }
            if (Looper.myLooper() == null) Looper.prepareMainLooper()
            val activityThread = Class.forName("android.app.ActivityThread")
            val thread = activityThread.getMethod("systemMain").invoke(null)
            val systemContext = activityThread.getMethod("getSystemContext").invoke(thread) as Context
            val context = systemContext.createPackageContext("com.android.shell", 0)
            val manager = requireNotNull(context.getSystemService(AppFunctionManager::class.java))
            val request = ExecuteAppFunctionRequest.Builder(AppFunctionName(
                envelope.getString("package"), envelope.getString("function"),
            )).setExtras(Bundle().apply {
                putString("osnative.action_id", actionId)
                putString("osnative.session_id", sessionId)
            }).setParameters(AppFunctionDocumentCodec.fromJson(
                envelope.getJSONObject("parameters"), actionId, "osnative.parameters",
            )).build()
            val result = CompletableFuture<ExecuteAppFunctionResponse>()
            val cancellation = CancellationSignal()
            manager.executeAppFunction(request, executor, cancellation,
                object : OutcomeReceiver<ExecuteAppFunctionResponse, AppFunctionException> {
                    override fun onResult(value: ExecuteAppFunctionResponse) { result.complete(value) }
                    override fun onError(error: AppFunctionException) { result.completeExceptionally(error) }
                })
            try {
                println(rawDocument(result.get(35, TimeUnit.SECONDS).resultDocument))
            } finally {
                cancellation.cancel()
            }
        } catch (error: Exception) {
            val cause = error.cause ?: error
            val code = (cause as? AppFunctionException)?.errorCode
            System.err.println("AppFunction transport failed: ${cause.message}" + if (code == null) "" else " (code $code)")
            kotlin.system.exitProcess(1)
        } finally {
            executor.shutdownNow()
        }
        kotlin.system.exitProcess(0)
    }

    private fun rawDocument(document: GenericDocument): JSONObject = JSONObject().apply {
        for (name in document.propertyNames) {
            val value = document.getProperty(name)
            put(name, when (value) {
                is Array<*> -> JSONArray().apply {
                    for (item in value) put(if (item is GenericDocument) rawDocument(item) else item)
                }
                null -> JSONObject.NULL
                else -> JSONArray(value)
            })
        }
    }
}
