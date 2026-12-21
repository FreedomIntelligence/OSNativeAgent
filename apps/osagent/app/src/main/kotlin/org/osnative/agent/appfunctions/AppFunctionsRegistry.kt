package org.osnative.agent.appfunctions

import android.app.AppInteractionAttribution
import android.app.appfunctions.AppFunctionException
import android.app.appfunctions.AppFunctionManager
import android.app.appfunctions.AppFunctionMetadata
import android.app.appfunctions.AppFunctionName
import android.app.appfunctions.AppFunctionObservation
import android.app.appfunctions.AppFunctionObserver
import android.app.appfunctions.AppFunctionSearchSpec
import android.app.appfunctions.ExecuteAppFunctionRequest
import android.app.appfunctions.ExecuteAppFunctionResponse
import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.CancellationSignal
import android.os.OutcomeReceiver
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import org.osnative.agent.broker.Availability
import org.osnative.agent.broker.Backend
import org.osnative.agent.broker.BrokerResult
import org.osnative.agent.broker.CapabilityDescriptor
import org.osnative.agent.broker.SideEffect
import org.osnative.agent.core.JsonSupport
import org.osnative.agent.ui.TrustedActionCoordinator
import org.osnative.agent.ui.ConfirmationPolicy
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

data class AppFunctionEntry(
    val name: AppFunctionName,
    val scope: Int,
    val enabled: Boolean,
    val description: String,
    val inputSchema: JSONObject,
    val outputSchema: JSONObject,
    val metadataDigest: String,
    val systemIndexed: Boolean,
    val descriptor: CapabilityDescriptor,
)

/** Dynamic AppFunctions discovery; it contains no provider package or function allowlist. */
class AppFunctionsRegistry(
    context: Context,
    private val onChanged: () -> Unit,
) {
    private val applicationContext = context.applicationContext
    private val manager = applicationContext.getSystemService(AppFunctionManager::class.java)
    private val declaredDiscovery = AppFunctionsManifestDiscovery(applicationContext)
    private val executor = Executor(Runnable::run)
    @Volatile private var entries: Map<String, AppFunctionEntry> = emptyMap()
    @Volatile private var observation: AppFunctionObservation? = null
    @Volatile private var packageReceiverRegistered = false
    @Volatile var lastDiscoveryError: String? = null
        private set

    fun start() {
        if (!packageReceiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_ADDED)
                addAction(Intent.ACTION_PACKAGE_REMOVED)
                addAction(Intent.ACTION_PACKAGE_REPLACED)
                addAction(Intent.ACTION_PACKAGE_CHANGED)
                addDataScheme("package")
            }
            applicationContext.registerReceiver(packageReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            packageReceiverRegistered = true
        }
        val service = manager
        if (service != null && observation == null) {
            observation = runCatching {
                service.observeAppFunctions(executor, object : AppFunctionObserver {
                    override fun onAppFunctionMetadataChanged(packageNames: Set<String>) = invalidate()
                    override fun onAppFunctionStatesChanged(functionNames: Set<AppFunctionName>) = invalidate()
                })
            }.getOrNull()
        }
        refresh()
    }

    fun stop() {
        observation?.cancel()
        observation = null
        if (packageReceiverRegistered) runCatching { applicationContext.unregisterReceiver(packageReceiver) }
        packageReceiverRegistered = false
    }

    fun descriptors(): List<CapabilityDescriptor> = entries.values.map(AppFunctionEntry::descriptor).sortedBy { it.toolName }

    fun entry(capabilityId: String): AppFunctionEntry? = entries[capabilityId]

    fun refresh(): List<CapabilityDescriptor> {
        val service = manager ?: run {
            entries = declaredDiscovery.discover().associate { item -> declaredEntry(item) }
            lastDiscoveryError = "AppFunctionManager is unavailable; provider declarations are discovery-only"
            return descriptors()
        }
        val metadataResult = call<List<AppFunctionMetadata>, Exception> { receiver ->
            service.searchAppFunctions(
                AppFunctionSearchSpec.Builder()
                    .setScopes(setOf(AppFunctionMetadata.SCOPE_GLOBAL, AppFunctionMetadata.SCOPE_ACTIVITY))
                    .build(),
                executor,
                receiver,
            )
        }
        val metadata = metadataResult.getOrElse { error ->
            lastDiscoveryError = safe(error)
            Log.w(TAG, "AppFunctions discovery unavailable: $lastDiscoveryError")
            emptyList()
        }
        if (metadata.isEmpty()) {
            val declared = declaredDiscovery.discover()
            entries = declared.associate { item -> declaredEntry(item) }
            lastDiscoveryError = if (declared.isEmpty()) null else
                "The stock build hid the AppFunctionManager index; provider declarations are visible but execution remains OS-blocked"
            return descriptors()
        }
        lastDiscoveryError = null
        val names = metadata.map(AppFunctionMetadata::getName)
        val states = if (names.isEmpty()) emptyMap() else call<List<android.app.appfunctions.AppFunctionState>, Exception> { receiver ->
            service.getAppFunctionStates(names, executor, receiver)
        }.getOrDefault(emptyList()).associateBy { it.functionName }
        val executionAllowed = executionPermissionGranted()
        entries = metadata.associate { item ->
            val name = item.name
            val raw = AppFunctionDocumentCodec.toRawJson(item.metadataDocument)
            val functionId = name.functionIdentifier
            val capabilityId = "${name.packageName}/$functionId"
            val enabled = states[name]?.isEnabled == true
            val declaredSideEffect = raw.indexedBoolean("osNativeSideEffect")
            val readOnly = declaredSideEffect == false ||
                (declaredSideEffect == null && READ_PATTERN.containsMatchIn(functionId))
            val availability = when {
                !enabled -> Availability.UNAVAILABLE
                !executionAllowed -> Availability.BLOCKED_BUILD
                else -> Availability.AVAILABLE
            }
            val reason = when {
                !enabled -> "APP_FUNCTION_DISABLED"
                !executionAllowed -> "EXECUTE_APP_FUNCTIONS_PERMISSION_BLOCKED"
                else -> null
            }
            val description = raw.indexedString("description").ifBlank {
                "Invoke $functionId from the dynamically discovered AppFunctions provider ${name.packageName}."
            }
            val input = raw.toInputSchema()
            val output = raw.toOutputSchema()
            val descriptor = CapabilityDescriptor(
                capabilityId = capabilityId,
                toolName = toolName(name),
                displayName = functionId,
                description = description,
                inputSchema = input,
                outputSchema = output,
                backend = Backend.ANDROID_APPFUNCTIONS,
                availability = availability,
                unavailableReason = reason,
                sideEffect = if (readOnly) SideEffect.READ_ONLY else SideEffect.REVERSIBLE,
                sensitivity = inferSensitivity(name),
                requiresUserPresence = item.scope == AppFunctionMetadata.SCOPE_ACTIVITY,
                providerPackage = name.packageName,
            )
            capabilityId to AppFunctionEntry(
                name, item.scope, enabled, description, input, output,
                JsonSupport.sha256(JsonSupport.canonical(raw)), true, descriptor,
            )
        }
        return descriptors()
    }

    fun execute(entry: AppFunctionEntry, arguments: JSONObject, sessionId: String, actionId: String): BrokerResult {
        val service = manager ?: return BrokerResult.failure("unavailable", "APP_FUNCTION_MANAGER_UNAVAILABLE", "AppFunctionManager is unavailable", Backend.ANDROID_APPFUNCTIONS)
        if (!entry.enabled) return BrokerResult.failure("unavailable", "APP_FUNCTION_DISABLED", "The installed AppFunction is disabled", Backend.ANDROID_APPFUNCTIONS)
        if (!entry.systemIndexed) return BrokerResult.failure("blocked", "APP_FUNCTION_SYSTEM_INDEX_BLOCKED", "Android exposed the installed provider declaration but did not authorize this ordinary APK to search or execute the AppFunctionManager index", Backend.ANDROID_APPFUNCTIONS)
        if (!executionPermissionGranted()) return BrokerResult.failure("blocked", "EXECUTE_PERMISSION_BLOCKED", "This stock API 37 build does not grant cross-package AppFunctions execution to an ordinary APK", Backend.ANDROID_APPFUNCTIONS)
        val movesMoney = "FINANCIAL" in entry.descriptor.sensitivity
        if (entry.descriptor.sideEffect != SideEffect.READ_ONLY && (movesMoney || ConfirmationPolicy.confirmsEverydayActions())) {
            val (_, confirmation) = TrustedActionCoordinator.confirmation(applicationContext, JSONObject()
                .put("title", "Confirm App action")
                .put("message", "Allow ${entry.name.packageName} to run ${entry.name.functionIdentifier}? The App declares that this changes state.")
                .put("summary", "${entry.name.packageName}: ${entry.name.functionIdentifier}"))
            val approved = runCatching { confirmation.get(10, TimeUnit.MINUTES).optBoolean("approved") }.getOrDefault(false)
            if (!approved) return BrokerResult.failure("denied", "USER_CONFIRMATION_REQUIRED", "The user did not approve the state-changing AppFunction", Backend.ANDROID_APPFUNCTIONS)
        }
        val fresh = call<List<AppFunctionMetadata>, Exception> { receiver ->
            service.searchAppFunctions(AppFunctionSearchSpec.Builder().setFunctionNames(setOf(entry.name)).build(), executor, receiver)
        }.getOrElse { error ->
            return BrokerResult.failure("failed", "APP_FUNCTION_SEARCH_FAILED", safe(error), Backend.ANDROID_APPFUNCTIONS, true)
        }.singleOrNull() ?: return BrokerResult.failure("unavailable", "APP_FUNCTION_REMOVED", "The function is no longer indexed", Backend.ANDROID_APPFUNCTIONS)
        val digest = JsonSupport.sha256(JsonSupport.canonical(AppFunctionDocumentCodec.toRawJson(fresh.metadataDocument)))
        if (digest != entry.metadataDigest) {
            invalidate()
            return BrokerResult.failure("stale_observation", "APP_FUNCTION_METADATA_CHANGED", "The AppFunction metadata changed; retry with the refreshed tool", Backend.ANDROID_APPFUNCTIONS, true)
        }
        val request = ExecuteAppFunctionRequest.Builder(entry.name)
            .setAttribution(AppInteractionAttribution.Builder(AppInteractionAttribution.INTERACTION_TYPE_USER_QUERY).build())
            .setExtras(Bundle().apply {
                putString("osnative.session_id", sessionId)
                putString("osnative.action_id", actionId)
            })
            .setParameters(AppFunctionDocumentCodec.fromJson(arguments, actionId, "osnative.parameters"))
            .build()
        val response = execute(service, request).getOrElse { error -> return when (error) {
            is SecurityException -> BrokerResult.failure("blocked", "EXECUTE_PERMISSION_BLOCKED", safe(error), Backend.ANDROID_APPFUNCTIONS)
            is AppFunctionException -> BrokerResult.failure(
                if (error.errorCode == AppFunctionException.ERROR_DENIED) "denied" else "failed",
                "APP_FUNCTION_${error.errorCode}",
                error.errorMessage ?: "AppFunction provider rejected the call",
                Backend.ANDROID_APPFUNCTIONS,
                error.errorCode == AppFunctionException.ERROR_SYSTEM_ERROR,
            )
            else -> BrokerResult.failure("failed", "APP_FUNCTION_FAILED", safe(error), Backend.ANDROID_APPFUNCTIONS, true)
        } }
        val handoff = response.extras.keySet().firstNotNullOfOrNull { key ->
            response.extras.getParcelable(key, android.app.PendingIntent::class.java)
        }
        val handoffOpened = if (handoff == null) false else runCatching { handoff.send(); true }.getOrDefault(false)
        return BrokerResult.success(JSONObject()
            .put("provider_package", entry.name.packageName)
            .put("function_id", entry.name.functionIdentifier)
            .put("provider_result", AppFunctionDocumentCodec.toJson(response.resultDocument, entry.outputSchema))
            .put("uri_grant_count", response.uriGrants.size)
            .put("trusted_handoff_available", handoff != null)
            .put("trusted_handoff_opened", handoffOpened),
            Backend.ANDROID_APPFUNCTIONS,
            actionId,
        )
    }

    private fun invalidate() {
        entries = emptyMap()
        refresh()
        onChanged()
    }

    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.data?.schemeSpecificPart == applicationContext.packageName) return
            Thread { invalidate() }.start()
        }
    }

    private fun declaredEntry(item: DeclaredAppFunction): Pair<String, AppFunctionEntry> {
        val name = AppFunctionName(item.packageName, item.functionId)
        val capabilityId = "${item.packageName}/${item.functionId}"
        val descriptor = CapabilityDescriptor(
            capabilityId = capabilityId,
            toolName = toolName(name),
            displayName = item.functionId,
            description = item.description,
            inputSchema = item.inputSchema,
            outputSchema = item.outputSchema,
            backend = Backend.ANDROID_APPFUNCTIONS,
            availability = Availability.BLOCKED_BUILD,
            unavailableReason = "APP_FUNCTION_SYSTEM_INDEX_BLOCKED",
            sideEffect = if (item.sideEffect) SideEffect.REVERSIBLE else SideEffect.READ_ONLY,
            sensitivity = inferSensitivity(name),
            requiresUserPresence = item.activityScope,
            providerPackage = item.packageName,
        )
        return capabilityId to AppFunctionEntry(
            name = name,
            scope = if (item.activityScope) AppFunctionMetadata.SCOPE_ACTIVITY else AppFunctionMetadata.SCOPE_GLOBAL,
            enabled = item.enabledByDefault,
            description = item.description,
            inputSchema = item.inputSchema,
            outputSchema = item.outputSchema,
            metadataDigest = item.metadataDigest,
            systemIndexed = false,
            descriptor = descriptor,
        )
    }

    private fun executionPermissionGranted(): Boolean =
        applicationContext.checkSelfPermission(EXECUTE_PERMISSION) == PackageManager.PERMISSION_GRANTED ||
            applicationContext.checkSelfPermission(EXECUTE_SYSTEM_PERMISSION) == PackageManager.PERMISSION_GRANTED

    private fun execute(service: AppFunctionManager, request: ExecuteAppFunctionRequest): Result<ExecuteAppFunctionResponse> {
        val cancellation = CancellationSignal()
        return call<ExecuteAppFunctionResponse, AppFunctionException> { receiver -> service.executeAppFunction(request, executor, cancellation, receiver) }
    }

    private fun <T, E : Exception> call(block: (OutcomeReceiver<T, E>) -> Unit): Result<T> {
        val result = AtomicReference<Result<T>>()
        val latch = CountDownLatch(1)
        return try {
            block(object : OutcomeReceiver<T, E> {
                override fun onResult(value: T) { result.set(Result.success(value)); latch.countDown() }
                override fun onError(error: E) { result.set(Result.failure(error)); latch.countDown() }
            })
            if (!latch.await(15, TimeUnit.SECONDS)) Result.failure(IllegalStateException("AppFunctions callback timed out"))
            else result.get() ?: Result.failure(IllegalStateException("AppFunctions callback missing"))
        } catch (error: Exception) {
            Result.failure(error)
        }
    }

    private fun toolName(name: AppFunctionName): String {
        val provider = name.packageName.substringAfterLast('.').slug().take(14).ifBlank { "app" }
        val identifier = name.functionIdentifier.removePrefix("osnative.")
            .replace(Regex("\\.v[0-9]+$"), "")
        // The provider already names the app/domain. Removing the leading
        // function namespace produces model-facing names such as
        // app_calendar_get_calendars_* instead of repeating
        // appfn_calendar_osnative_calendar_* and truncating the operation.
        val operation = identifier.substringAfter('.', identifier).slug().take(32).ifBlank { "function" }
        val hash = JsonSupport.sha256("${name.packageName}\u0000${name.functionIdentifier}").take(8)
        return "app_${provider}_${operation}_$hash"
    }

    private fun String.slug(): String = lowercase().replace(Regex("[^a-z0-9_]+"), "_").trim('_')
    private fun inferSensitivity(name: AppFunctionName): Set<String> = when {
        name.functionIdentifier.contains("payment", true) || name.packageName.contains("payment", true) -> setOf("FINANCIAL")
        name.functionIdentifier.contains("identity", true) || name.functionIdentifier.contains("gallery", true) -> setOf("PERSONAL_MEDIA")
        name.packageName.contains("message", true) -> setOf("COMMUNICATION")
        name.packageName.contains("calendar", true) -> setOf("CALENDAR")
        else -> setOf("APP_DATA")
    }

    private fun safe(error: Throwable): String = (error.message ?: error.javaClass.simpleName).replace(Regex("(?:/[^\\s]+)+"), "<path>").take(512)

    companion object {
        private const val TAG = "OsNativeAppFunctions"
        private const val EXECUTE_PERMISSION = "android.permission.EXECUTE_APP_FUNCTIONS"
        private const val EXECUTE_SYSTEM_PERMISSION = "android.permission.EXECUTE_APP_FUNCTIONS_SYSTEM"
        private val READ_PATTERN = Regex("(^|[._-])(get|query|search|list|status|preview|find|read|open)([._-]|$)", RegexOption.IGNORE_CASE)
    }
}

private fun JSONObject.toInputSchema(): JSONObject {
    val properties = JSONObject()
    val required = JSONArray()
    optJSONArray("parameters")?.let { parameters -> repeat(parameters.length()) { index ->
        val parameter = parameters.optJSONObject(index) ?: return@repeat
        val name = parameter.indexedString("name")
        if (name.isNotBlank()) {
            properties.put(name, parameter.indexedDocument("dataTypeMetadata")?.toSupportedSchema() ?: JSONObject())
            if (parameter.indexedBoolean("isRequired") == true) required.put(name)
        }
    } }
    return JsonSupport.objectSchema(properties, required)
}

private fun JSONObject.toOutputSchema(): JSONObject =
    indexedDocument("response")?.indexedDocument("valueType")?.toSupportedSchema() ?: JsonSupport.openObjectSchema()

private fun JSONObject.toSupportedSchema(): JSONObject {
    val schema = when (indexedLong("type")?.toInt()) {
        0 -> JSONObject().put("type", "null")
        1 -> JSONObject().put("type", "boolean")
        2, 8 -> JSONObject().put("type", "string")
        3 -> {
            val properties = JSONObject()
            optJSONArray("properties")?.let { values -> repeat(values.length()) { index ->
                val property = values.optJSONObject(index) ?: return@repeat
                val name = property.indexedString("name")
                if (name.isNotBlank()) properties.put(name, property.indexedDocument("dataTypeMetadata")?.toSupportedSchema() ?: JSONObject())
            } }
            JsonSupport.objectSchema(properties, JSONArray(), false)
        }
        4, 5 -> JSONObject().put("type", "number")
        6, 7 -> JSONObject().put("type", "integer")
        10 -> JSONObject().put("type", "array").put("items", indexedDocument("itemType")?.toSupportedSchema() ?: JSONObject())
        else -> JsonSupport.openObjectSchema()
    }
    return if (indexedBoolean("isNullable") == true && schema.optString("type") != "null") {
        JSONObject().put("oneOf", JSONArray().put(schema).put(JSONObject().put("type", "null")))
    } else schema
}

private fun JSONObject.indexedString(name: String): String = optJSONArray(name)?.optString(0).orEmpty()
private fun JSONObject.indexedBoolean(name: String): Boolean? = optJSONArray(name)?.takeIf { it.length() > 0 }?.let { runCatching { it.getBoolean(0) }.getOrNull() }
private fun JSONObject.indexedLong(name: String): Long? = optJSONArray(name)?.takeIf { it.length() > 0 }?.let { runCatching { it.getLong(0) }.getOrNull() }
private fun JSONObject.indexedDocument(name: String): JSONObject? = optJSONArray(name)?.optJSONObject(0)
