package org.osnative.agent.appfunctions

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import org.osnative.agent.core.JsonSupport
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import javax.xml.parsers.DocumentBuilderFactory

data class DeclaredAppFunction(
    val packageName: String,
    val functionId: String,
    val enabledByDefault: Boolean,
    val activityScope: Boolean,
    val description: String,
    val sideEffect: Boolean,
    val inputSchema: JSONObject,
    val outputSchema: JSONObject,
    val metadataDigest: String,
)

/**
 * Reads the platform AppFunctions declarations of dynamically visible provider
 * services. This is a discovery-only fallback for stock builds that hide the
 * AppFunctionManager index from ordinary apps; execution still goes exclusively
 * through AppFunctionManager and is never simulated.
 */
class AppFunctionsManifestDiscovery(private val context: Context) {
    fun discover(): List<DeclaredAppFunction> {
        val manager = context.packageManager
        val providers = manager.queryIntentServices(
            Intent(APP_FUNCTION_SERVICE),
            PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong()),
        )
        Log.i(TAG, "Discovered ${providers.size} visible AppFunctionService providers")
        return providers.asSequence()
            .mapNotNull { it.serviceInfo }
            .filter { it.permission == BIND_PERMISSION }
            .distinctBy { "${it.packageName}/${it.name}" }
            .sortedWith(compareBy({ it.packageName }, { it.name }))
            .take(MAX_PROVIDERS)
            .flatMap { service ->
                runCatching {
                    val component = ComponentName(service.packageName, service.name)
                    val property = manager.getProperty(PROPERTY_APP_FUNCTIONS, component)
                    val assetName = property.string ?: throw IllegalArgumentException("AppFunctions property is not a string")
                    require(ASSET_NAME.matches(assetName)) { "invalid AppFunctions asset name" }
                    val packageContext = context.createPackageContext(service.packageName, Context.CONTEXT_IGNORE_SECURITY)
                    val bytes = packageContext.assets.open(assetName).use { it.readBounded() }
                    parse(service.packageName, bytes)
                }.onFailure { error ->
                    Log.w(TAG, "Could not read ${service.packageName}/${service.name}: ${error.message}")
                }.getOrDefault(emptyList()).asSequence()
            }
            .distinctBy { "${it.packageName}/${it.functionId}" }
            .take(MAX_FUNCTIONS)
            .toList()
    }

    private fun parse(packageName: String, bytes: ByteArray): List<DeclaredAppFunction> {
        val xmlHeaderCheck = bytes.toString(Charsets.UTF_8).uppercase()
        require("<!DOCTYPE" !in xmlHeaderCheck && "<!ENTITY" !in xmlHeaderCheck) { "DTD/entity declarations are forbidden" }
        val factory = DocumentBuilderFactory.newInstance()
        val root = factory.newDocumentBuilder().parse(ByteArrayInputStream(bytes)).documentElement
        require(root.tagName == "appfunctions") { "unexpected AppFunctions document root" }
        val documentDigest = JsonSupport.sha256(bytes)
        return root.directChildren("appfunction").mapNotNull { function ->
            val functionId = function.directText("id").takeIf { FUNCTION_ID.matches(it) } ?: return@mapNotNull null
            val description = function.directText("description").take(MAX_DESCRIPTION).ifBlank {
                "Invoke $functionId from the dynamically discovered AppFunctions provider $packageName."
            }
            val parameters = function.directChildren("parameters")
            val properties = JSONObject()
            val required = JSONArray()
            for (parameter in parameters.take(MAX_PARAMETERS)) {
                val name = parameter.directText("name")
                if (!FIELD_NAME.matches(name) || properties.has(name)) continue
                properties.put(name, parameter.directChild("dataTypeMetadata")?.toSchema(0) ?: JSONObject())
                if (parameter.directText("isRequired").equals("true", true)) required.put(name)
            }
            val response = function.directChild("response")?.directChild("valueType")?.toSchema(0)
                ?: JsonSupport.openObjectSchema()
            DeclaredAppFunction(
                packageName = packageName,
                functionId = functionId,
                enabledByDefault = !function.directText("enabledByDefault").equals("false", true),
                activityScope = function.directText("scope").equals("activity", true),
                description = description,
                sideEffect = function.directText("osNativeSideEffect").equals("true", true),
                inputSchema = JsonSupport.objectSchema(properties, required),
                outputSchema = response,
                metadataDigest = JsonSupport.sha256("$documentDigest\u0000$functionId"),
            )
        }
    }

    private fun Element.toSchema(depth: Int): JSONObject {
        if (depth >= MAX_SCHEMA_DEPTH) return JsonSupport.openObjectSchema()
        val schema = when (directText("type").toIntOrNull()) {
            0 -> JSONObject().put("type", "null")
            1 -> JSONObject().put("type", "boolean")
            2, 8 -> JSONObject().put("type", "string")
            3 -> {
                val properties = JSONObject()
                for (property in directChildren("properties").take(MAX_PROPERTIES)) {
                    val name = property.directText("name")
                    if (FIELD_NAME.matches(name) && !properties.has(name)) {
                        properties.put(name, property.directChild("dataTypeMetadata")?.toSchema(depth + 1) ?: JSONObject())
                    }
                }
                JsonSupport.objectSchema(
                    properties,
                    JSONArray(directChildren("required").map { it.textContent.trim() }.filter(FIELD_NAME::matches).distinct()),
                )
            }
            4, 5 -> JSONObject().put("type", "number")
            6, 7 -> JSONObject().put("type", "integer")
            10 -> JSONObject().put("type", "array")
                .put("items", directChild("itemType")?.toSchema(depth + 1) ?: JSONObject())
            else -> JsonSupport.openObjectSchema()
        }
        return if (directText("isNullable").equals("true", true) && schema.optString("type") != "null") {
            JSONObject().put("oneOf", JSONArray().put(schema).put(JSONObject().put("type", "null")))
        } else schema
    }

    private fun Element.directChildren(tag: String): List<Element> = buildList {
        val values = childNodes
        for (index in 0 until values.length) {
            val child = values.item(index)
            if (child is Element && child.tagName == tag) add(child)
        }
    }

    private fun Element.directChild(tag: String): Element? = directChildren(tag).firstOrNull()
    private fun Element.directText(tag: String): String = directChild(tag)?.textContent?.trim().orEmpty()

    private fun InputStream.readBounded(): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        while (true) {
            val count = read(buffer)
            if (count < 0) break
            require(output.size() + count <= MAX_METADATA_BYTES) { "AppFunctions metadata is too large" }
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    companion object {
        private const val APP_FUNCTION_SERVICE = "android.app.appfunctions.AppFunctionService"
        private const val TAG = "OsNativeAppFunctions"
        private const val BIND_PERMISSION = "android.permission.BIND_APP_FUNCTION_SERVICE"
        private const val PROPERTY_APP_FUNCTIONS = "android.app.appfunctions"
        private const val MAX_PROVIDERS = 128
        private const val MAX_FUNCTIONS = 384
        private const val MAX_METADATA_BYTES = 2 * 1024 * 1024
        private const val MAX_DESCRIPTION = 4_096
        private const val MAX_PARAMETERS = 64
        private const val MAX_PROPERTIES = 128
        private const val MAX_SCHEMA_DEPTH = 12
        private val ASSET_NAME = Regex("[A-Za-z0-9_.-]{1,160}\\.xml")
        private val FUNCTION_ID = Regex("[A-Za-z0-9_.:#/-]{1,200}")
        private val FIELD_NAME = Regex("[A-Za-z_][A-Za-z0-9_.-]{0,79}")
    }
}
