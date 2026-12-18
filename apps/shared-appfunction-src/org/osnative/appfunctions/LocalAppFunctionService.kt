package org.osnative.appfunctions

import android.app.appfunctions.*
import android.app.appsearch.GenericDocument
import android.content.pm.SigningInfo
import android.os.CancellationSignal
import android.os.OutcomeReceiver
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.w3c.dom.Element
import javax.xml.parsers.DocumentBuilderFactory

/** Product-only AppFunction transport. Inputs are validated against the APK's indexed metadata. */
abstract class LocalAppFunctionService : AppFunctionService() {
    protected abstract val metadataAsset: String
    protected abstract suspend fun execute(function: String, args: JSONObject, caller: String): JSONObject
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val schemas by lazy {
        assets.open(metadataAsset).use { stream ->
            val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(stream)
                .getElementsByTagName("appfunction")
            (0 until nodes.length).associate { i ->
                val node = nodes.item(i) as Element
                val params = node.getElementsByTagName("parameters")
                node.text("id") to (0 until params.length).associate { j ->
                    val p = params.item(j) as Element
                    p.text("name") to Pair(p.text("type").toInt(), p.text("isRequired") == "true")
                }
            }
        }
    }

    override fun onExecuteFunction(request: ExecuteAppFunctionRequest, callingPackage: String,
        callingPackageSigningInfo: SigningInfo, cancellationSignal: CancellationSignal,
        callback: OutcomeReceiver<ExecuteAppFunctionResponse, AppFunctionException>) {
        scope.launch {
            try {
                if (cancellationSignal.isCanceled) {
                    callback.onError(AppFunctionException(AppFunctionException.ERROR_CANCELLED, "cancelled before dispatch"))
                    return@launch
                }
                val schema = schemas[request.functionIdentifier] ?: throw IllegalArgumentException("unknown function")
                val input = request.parameters
                require(input.propertyNames.all { it in schema }) { "unknown parameter" }
                val args = JSONObject()
                schema.forEach { (name, spec) ->
                    if (name !in input.propertyNames) require(!spec.second) { "missing $name" }
                    else when (spec.first) {
                        8 -> {
                            val values = input.getProperty(name) as? Array<*>
                            require(values != null && values.size == 1 && values[0] is String) { "$name must be one string" }
                            val value = values[0] as String
                            require(value.length <= 4096 && (!spec.second || value.isNotBlank())) { "invalid $name" }
                            args.put(name, value)
                        }
                        6 -> {
                            val values = input.getProperty(name) as? LongArray
                            require(values != null && values.size == 1) { "$name must be one integer" }
                            args.put(name, values[0])
                        }
                        else -> throw IllegalArgumentException("unsupported input type")
                    }
                }
                val data = execute(request.functionIdentifier, args, callingPackage)
                callback.onResult(ExecuteAppFunctionResponse(document(JSONObject()
                    .put("code", 0).put("message", "ok").put("data", data), "local_response_v1")))
            } catch (failure: IllegalArgumentException) {
                callback.onError(AppFunctionException(AppFunctionException.ERROR_INVALID_ARGUMENT, failure.message.orEmpty().take(300)))
            } catch (failure: Exception) {
                callback.onError(AppFunctionException(AppFunctionException.ERROR_APP_UNKNOWN_ERROR, "product operation failed"))
            }
        }
    }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    private fun Element.text(tag: String): String = getElementsByTagName(tag).item(0).textContent

    private fun document(value: JSONObject, schema: String, id: String = "result", depth: Int = 0): GenericDocument {
        require(depth <= 6) { "result nesting too deep" }
        val builder = GenericDocument.Builder<GenericDocument.Builder<*>>(packageName, id, schema)
        value.keys().forEach { name ->
            when (val item = value.get(name)) {
                JSONObject.NULL -> Unit
                is String -> builder.setPropertyString(name, item)
                is Boolean -> builder.setPropertyBoolean(name, item)
                is Int, is Long -> builder.setPropertyLong(name, (item as Number).toLong())
                is Number -> builder.setPropertyDouble(name, item.toDouble())
                is JSONObject -> builder.setPropertyDocument(name, document(item, "$schema.$name", name, depth + 1))
                is JSONArray -> if (item.length() > 0) {
                    when (item.get(0)) {
                        is String -> builder.setPropertyString(name, *Array(item.length()) { item.getString(it) })
                        is JSONObject -> builder.setPropertyDocument(name, *Array(item.length()) {
                            document(item.getJSONObject(it), "$schema.$name", "$name-$it", depth + 1)
                        })
                        else -> throw IllegalArgumentException("unsupported result array")
                    }
                }
            }
        }
        return builder.build()
    }
}
