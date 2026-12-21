package org.osnative.agent.broker

import org.json.JSONArray
import org.json.JSONObject
import org.osnative.agent.appfunctions.AppFunctionsRegistry
import org.osnative.agent.core.JsonSupport
import org.osnative.agent.core.PrivacyRedactor
import org.osnative.agent.monitor.MonitorRegistry
import org.osnative.agent.storage.AgentStore
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class ToolBroker(
    private val store: AgentStore,
    private val staticCatalog: StaticCapabilityCatalog,
    private val appFunctions: AppFunctionsRegistry,
    private val monitors: MonitorRegistry,
    private val system: SystemCapabilityExecutor,
) {
    @Volatile var auditSink: ((JSONObject) -> Unit)? = null
    private val completed = ConcurrentHashMap<String, BrokerResult>()
    @Volatile private var globallyStopped = false
    @Volatile private var agentEnabled = false

    fun descriptors(): List<CapabilityDescriptor> = (staticCatalog.descriptors() + visibleAppFunctions())
        .sortedBy(CapabilityDescriptor::toolName)

    fun snapshot(): JSONObject {
        val capabilities = JSONArray(descriptors().map(CapabilityDescriptor::toJson))
        val digestInput = JSONObject().put("capabilities", capabilities)
        return JSONObject()
            .put("snapshot_id", "catalog_${JsonSupport.sha256(JsonSupport.canonical(digestInput)).take(32)}")
            .put("generated_at", JsonSupport.now())
            .put("static_tool_count", staticCatalog.descriptors().size + StaticCapabilityCatalog.CONTROL_TOOL_NAMES.size)
            .put("projected_static_count", staticCatalog.descriptors().size)
            .put("appfunction_count", visibleAppFunctions().size)
            .put("appfunction_discovery_error", appFunctions.lastDiscoveryError ?: JSONObject.NULL)
            .put("capabilities", capabilities)
    }

    fun execute(request: BrokerRequest): BrokerResult {
        val replayKey = "${request.sessionId}\u0000${request.callId}"
        completed[replayKey]?.let { return it }
        if (!agentEnabled && request.capabilityId !in setOf("privacy.permissions_status", "privacy.audit_query")) {
            return settleAudit(request, BrokerResult.failure("blocked", "AGENT_DISABLED", "The user disabled Agent activation", Backend.ADAPTER_POLICY))
        }
        if (globallyStopped && request.capabilityId !in setOf("privacy.permissions_status", "privacy.audit_query")) {
            return settleAudit(request, BrokerResult.failure("blocked", "EMERGENCY_STOP_ACTIVE", "The user stopped all Agent capability execution", Backend.ADAPTER_POLICY))
        }
        if (!store.hasSession(request.sessionId)) {
            return settleAudit(request, BrokerResult.failure("denied", "UNKNOWN_SESSION", "The tool call is not bound to an accepted Android Session", Backend.ADAPTER_POLICY))
        }
        if (JsonSupport.canonical(request.arguments).toByteArray().size > MAX_ARGUMENT_BYTES) {
            return settleAudit(request, BrokerResult.failure("failed", "ARGUMENTS_TOO_LARGE", "Tool arguments exceed the Android Broker limit", Backend.ADAPTER_POLICY))
        }
        if (request.capabilityId == PROFILE_RESOLVE_CAPABILITY) return resolveProfile(request)
        val descriptor = descriptor(request.capabilityId)
        val schema = when (request.capabilityId) {
            "os.search_tools", "os.monitor.register", "os.monitor.remove", "os.monitor.list", "notify_user" -> null
            else -> descriptor?.inputSchema
        }
        if (schema != null) {
            val violations = validate(schema, request.arguments, "arguments")
            if (violations.isNotEmpty()) {
                return settleAudit(request, BrokerResult.failure("failed", "INVALID_ARGUMENTS", violations.joinToString("; ").take(512), descriptor?.backend ?: Backend.ADAPTER_POLICY))
            }
        }
        val actionId = descriptor?.takeIf { it.sideEffect != SideEffect.READ_ONLY }?.let { "action-${UUID.randomUUID()}" }
        val result = when (request.capabilityId) {
            "os.search_tools" -> search(request.arguments)
            "os.monitor.register" -> brokerTry(Backend.OS_SCHEDULED) { BrokerResult.success(monitors.register(request.sessionId, request.arguments), Backend.OS_SCHEDULED, actionId) }
            "os.monitor.remove" -> brokerTry(Backend.OS_SCHEDULED) { BrokerResult.success(monitors.remove(request.sessionId, request.arguments.getString("monitor_id")), Backend.OS_SCHEDULED, actionId) }
            "os.monitor.list" -> brokerTry(Backend.OS_SCHEDULED) { BrokerResult.success(monitors.list(request.sessionId), Backend.OS_SCHEDULED) }
            "notify_user" -> system.execute("system_notification_post", request.copy(arguments = JSONObject(request.arguments.toString())
                .put("title", request.arguments.optString("title", "OS-native Agent"))
                .put("body", request.arguments.optString("body", request.arguments.optString("message")))), actionId)
            else -> {
                val appEntry = appFunctions.entry(request.capabilityId)
                when {
                    appEntry != null && isInternalFacadeProvider(appEntry.descriptor) -> BrokerResult.failure(
                        "unavailable",
                        "INTERNAL_FACADE_ONLY",
                        "This provider is exposed to the model only through its OS system facade",
                        Backend.ADAPTER_POLICY,
                    )
                    appEntry != null -> appFunctions.execute(appEntry, request.arguments, request.sessionId, actionId ?: "action-${UUID.randomUUID()}")
                    descriptor != null -> system.execute(descriptor.toolName, request, actionId)
                    else -> BrokerResult.failure("unavailable", "UNKNOWN_CAPABILITY", "The capability is not present in the current Android snapshot", Backend.ADAPTER_POLICY)
                }
            }
        }
        val redacted = redact(result)
        val settled = settleAudit(request, redacted)
        if (settled.status in TERMINAL_STATUSES) completed[replayKey] = settled
        if (completed.size > 2_000) completed.keys.take(500).forEach(completed::remove)
        return settled
    }

    fun setEmergencyStopped(value: Boolean) { globallyStopped = value }

    fun setAgentEnabled(value: Boolean) { agentEnabled = value }

    fun clearRunState() {
        completed.clear()
        globallyStopped = false
    }

    private fun descriptor(capabilityId: String): CapabilityDescriptor? =
        descriptors().firstOrNull { it.capabilityId == capabilityId }

    private fun visibleAppFunctions(): List<CapabilityDescriptor> = appFunctions.descriptors()
        .filterNot(::isInternalFacadeProvider)

    private fun isInternalFacadeProvider(descriptor: CapabilityDescriptor): Boolean =
        descriptor.providerPackage == CALENDAR_FACADE_PROVIDER

    private fun search(arguments: JSONObject): BrokerResult {
        val query = arguments.optString("query").lowercase().trim()
        val packageName = arguments.optString("package_name").takeIf(String::isNotBlank)
        val sideEffect = arguments.optString("side_effect", "any")
        val includeUnavailable = arguments.optBoolean("include_unavailable", false)
        val includeBridgeableAppFunctions = arguments.optBoolean("include_bridgeable_appfunctions", false)
        val bridgeAllowsSideEffects = arguments.optBoolean("bridge_allow_side_effects", false)
        val limit = arguments.optInt("limit", DEFAULT_SEARCH_LIMIT).coerceIn(1, MAX_SEARCH_LIMIT)
        fun bridgeBacked(descriptor: CapabilityDescriptor): Boolean =
            includeBridgeableAppFunctions && descriptor.backend == Backend.ANDROID_APPFUNCTIONS &&
                descriptor.availability == Availability.BLOCKED_BUILD &&
                (descriptor.sideEffect == SideEffect.READ_ONLY || bridgeAllowsSideEffects)
        // Natural-language queries are multi-word; a full-string substring match almost
        // never hits. Score by distinct query tokens present in any searchable field.
        val tokens = query.split(Regex("[^a-z0-9_.]+")).filter { it.length >= 2 }.distinct()
        val scored = descriptors().asSequence()
            .filter {
                includeUnavailable || it.availability == Availability.AVAILABLE ||
                    bridgeBacked(it)
            }
            .filter { packageName == null || it.providerPackage == packageName }
            .filter { sideEffect == "any" || it.sideEffect.wire == sideEffect }
            .map { descriptor ->
                if (tokens.isEmpty()) return@map descriptor to 1
                val haystack = listOf(
                    descriptor.toolName, descriptor.capabilityId, descriptor.displayName,
                    descriptor.description, descriptor.providerPackage,
                ).joinToString("\n").lowercase()
                descriptor to tokens.count { token -> haystack.contains(token) }
            }
            .filter { it.second > 0 }
            .sortedByDescending { it.second }
            .take(limit)
            .map { it.first }
            .toList()
        // Search is a routing primitive, not another complete catalog snapshot.
        // Return only fields needed to choose and call a capability so every
        // search does not re-inject dozens of output schemas into model context.
        val matches = scored.map { compactSearchResult(it, bridgeBacked(it)) }
        return BrokerResult.success(JSONObject().put("matches", JSONArray(matches)).put("catalog_size", descriptors().size)
            .put("applied_filters", JSONObject().put("side_effect", sideEffect).put("package_name", packageName ?: JSONObject.NULL))
            .apply {
                if (matches.isEmpty()) put("hint", "No matching capability under these filters. Retry with side_effect=any and, if needed, omit package_name; an empty filtered search does not establish that a capability is absent.")
            }, Backend.ADAPTER_POLICY)
    }

    private fun compactSearchResult(descriptor: CapabilityDescriptor, bridgeBacked: Boolean): JSONObject = JSONObject()
        .put("capability_id", descriptor.capabilityId)
        .put("tool_name", descriptor.toolName)
        .put("display_name", descriptor.displayName)
        .put("description", descriptor.description.take(480))
        .put("provider_package", descriptor.providerPackage)
        .put("input_schema", descriptor.inputSchema)
        .put("backend", if (bridgeBacked) "ADB_SHELL_BRIDGE" else descriptor.backend.name)
        .put("availability", if (bridgeBacked) Availability.AVAILABLE.wire else descriptor.availability.wire)
        .apply {
            if (bridgeBacked) {
                put("catalog_availability", descriptor.availability.wire)
                put("system_broker", "AppFunctionManagerService")
                put("caller_identity", "com.android.shell")
            }
        }
        .put("side_effect", descriptor.sideEffect.wire)
        .put("requires_user_presence", descriptor.requiresUserPresence)

    /**
     * Runtime-only: the AppFunction bridge resolves {{profile:field}} placeholders here.
     * The values are returned unredacted to the runtime, never listed in the catalog,
     * and the audit row records only which fields were resolved.
     */
    private fun resolveProfile(request: BrokerRequest): BrokerResult {
        val names = request.arguments.optJSONArray("fields")
            ?.let { array -> (0 until array.length()).map(array::optString).filter(String::isNotBlank) }
            .orEmpty()
        if (names.isEmpty() || names.size > 16) {
            return settleAudit(request, BrokerResult.failure("failed", "INVALID_ARGUMENTS", "Supply 1-16 profile field names", Backend.ADAPTER_POLICY))
        }
        val values = try {
            system.resolveProfileValues(names)
        } catch (error: IllegalArgumentException) {
            return settleAudit(request, BrokerResult.failure("failed", "PROFILE_FIELD_UNAVAILABLE", error.message ?: "Unknown profile field", Backend.ADAPTER_POLICY))
        }
        val audited = settleAudit(request, BrokerResult.success(JSONObject().put("resolved_fields", JSONArray(names)), Backend.ADAPTER_POLICY))
        return BrokerResult.success(JSONObject().put("values", values), Backend.ADAPTER_POLICY).withAudit(audited.auditId ?: "")
    }

    private fun redact(result: BrokerResult): BrokerResult {
        val data = result.data ?: return result
        val classes = linkedSetOf<String>()
        val redacted = redactValue(data, classes, "") as JSONObject
        val summary = JSONObject()
            .put("applied", classes.isNotEmpty() || result.redaction?.optBoolean("applied") == true)
            .put("classes", JSONArray(classes + (result.redaction?.optJSONArray("classes")?.let { array ->
                (0 until array.length()).map(array::optString)
            } ?: emptyList())))
            .put("masked_regions", result.redaction?.optInt("masked_regions", redacted.optInt("masked_regions", 0)) ?: redacted.optInt("masked_regions", 0))
        return result.copy(data = redacted, redaction = summary)
    }

    private fun redactValue(value: Any?, classes: MutableSet<String>, key: String): Any? = when {
        value == null || value == JSONObject.NULL -> JSONObject.NULL
        key == "data_base64" -> value
        value is String -> PrivacyRedactor.text(value).also { classes += it.classes }.text
        value is JSONArray -> JSONArray().apply { repeat(value.length()) { put(redactValue(value.opt(it), classes, key)) } }
        value is JSONObject -> JSONObject().apply { value.keys().forEach { child -> put(child, redactValue(value.opt(child), classes, child)) } }
        else -> value
    }

    private fun settleAudit(request: BrokerRequest, result: BrokerResult): BrokerResult {
        val row = store.audit(
            sessionId = request.sessionId,
            callId = request.callId,
            capabilityId = request.capabilityId,
            backend = result.backend.name,
            decision = result.status,
            request = request.arguments,
            result = result.toJson(),
            redaction = result.redaction ?: JSONObject(),
        )
        auditSink?.invoke(JSONObject(row.toString()).put("session_id", request.sessionId).put("call_id", request.callId).put("capability_id", request.capabilityId))
        return result.withAudit(row.getString("audit_id"))
    }

    private fun brokerTry(backend: Backend, block: () -> BrokerResult): BrokerResult = try {
        block()
    } catch (error: IllegalArgumentException) {
        BrokerResult.failure("failed", "INVALID_ARGUMENTS", error.message ?: "invalid arguments", backend)
    } catch (error: Exception) {
        BrokerResult.failure("failed", "BROKER_FAILURE", error.message ?: "broker failure", backend, true)
    }

    private fun validate(schema: JSONObject, value: Any?, path: String): List<String> {
        val violations = mutableListOf<String>()
        fun walk(node: JSONObject, current: Any?, currentPath: String, depth: Int) {
            if (depth > 16) { violations += "$currentPath exceeds schema depth"; return }
            val oneOf = node.optJSONArray("oneOf")
            if (oneOf != null) {
                val valid = (0 until oneOf.length()).count { index -> validate(oneOf.getJSONObject(index), current, currentPath).isEmpty() }
                if (valid != 1) violations += "$currentPath does not match exactly one allowed shape"
                return
            }
            when (node.optString("type")) {
                "object" -> {
                    if (current !is JSONObject) { violations += "$currentPath must be an object"; return }
                    val properties = node.optJSONObject("properties") ?: JSONObject()
                    val required = node.optJSONArray("required") ?: JSONArray()
                    repeat(required.length()) { if (!current.has(required.getString(it))) violations += "$currentPath.${required.getString(it)} is required" }
                    if (!node.optBoolean("additionalProperties", true)) current.keys().forEach { if (!properties.has(it)) violations += "$currentPath.$it is not allowed" }
                    current.keys().forEach { key -> properties.optJSONObject(key)?.let { walk(it, current.opt(key), "$currentPath.$key", depth + 1) } }
                }
                "array" -> {
                    if (current !is JSONArray) { violations += "$currentPath must be an array"; return }
                    node.optJSONObject("items")?.let { item -> repeat(current.length()) { walk(item, current.opt(it), "$currentPath[$it]", depth + 1) } }
                }
                "string" -> if (current !is String) violations += "$currentPath must be a string"
                "integer" -> if (current !is Number || current.toDouble() % 1.0 != 0.0) violations += "$currentPath must be an integer"
                "number" -> if (current !is Number) violations += "$currentPath must be a number"
                "boolean" -> if (current !is Boolean) violations += "$currentPath must be a boolean"
                "null" -> if (current != null && current != JSONObject.NULL) violations += "$currentPath must be null"
            }
            val allowed = node.optJSONArray("enum")
            if (allowed != null && (0 until allowed.length()).none { allowed.opt(it) == current }) violations += "$currentPath is not in enum"
        }
        walk(schema, value, path, 0)
        return violations.take(20)
    }

    companion object {
        private const val MAX_ARGUMENT_BYTES = 256 * 1024
        /** Runtime-only profile resolver for the AppFunction bridge; never in the model catalog. */
        const val PROFILE_RESOLVE_CAPABILITY = "os.personal_profile.resolve"
        private const val DEFAULT_SEARCH_LIMIT = 5
        private const val MAX_SEARCH_LIMIT = 10
        private const val CALENDAR_FACADE_PROVIDER = "com.dynamicworld.calendar"
        private val TERMINAL_STATUSES = setOf("success", "denied", "blocked", "unavailable", "failed", "stale_observation", "user_action_required")
    }
}
