package org.osnative.agent.broker

import org.json.JSONArray
import org.json.JSONObject

enum class Backend {
    OS_NATIVE_SYSTEM_API,
    /** Explicit cross-package binding to an OS-owned app whose UI shares the same domain state. */
    OS_APP_BINDING,
    OS_NATIVE_INTENT,
    OS_NATIVE_GUI,
    ANDROID_APPFUNCTIONS,
    ANDROID_ISOLATED_PROCESS,
    ADAPTER_POLICY,
    OS_SCHEDULED,
}

enum class Availability(val wire: String) {
    AVAILABLE("available"),
    USER_ACTION_REQUIRED("user_action_required"),
    BLOCKED_BUILD("blocked_build"),
    UNAVAILABLE("unavailable"),
}

enum class SideEffect(val wire: String) {
    READ_ONLY("none"),
    REVERSIBLE("reversible"),
    IRREVERSIBLE("irreversible"),
}

data class CapabilityDescriptor(
    val capabilityId: String,
    val toolName: String,
    val displayName: String,
    val description: String,
    val inputSchema: JSONObject,
    val outputSchema: JSONObject,
    val backend: Backend,
    val availability: Availability = Availability.AVAILABLE,
    val unavailableReason: String? = null,
    val sideEffect: SideEffect = SideEffect.READ_ONLY,
    val sensitivity: Set<String> = emptySet(),
    val requiresUserPresence: Boolean = false,
    val providerPackage: String = "android",
) {
    fun toJson(): JSONObject = JSONObject()
        .put("capability_id", capabilityId)
        .put("tool_name", toolName)
        .put("display_name", displayName)
        .put("description", description)
        .put("provider_kind", if (backend == Backend.ANDROID_APPFUNCTIONS) "app_function" else "android_system")
        .put("provider_package", providerPackage)
        .put("input_schema", inputSchema)
        .put("output_schema", outputSchema)
        .put("backend", backend.name)
        .put("availability", availability.wire)
        .put("unavailable_reason", unavailableReason ?: JSONObject.NULL)
        .put("side_effect", sideEffect.wire)
        .put("sensitivity", JSONArray(sensitivity.sorted()))
        .put("requires_user_presence", requiresUserPresence)
}

data class BrokerRequest(
    val sessionId: String,
    val callId: String,
    val capabilityId: String,
    val arguments: JSONObject,
)

data class BrokerResult(
    val status: String,
    val data: JSONObject? = null,
    val backend: Backend,
    val actionId: String? = null,
    val auditId: String? = null,
    val redaction: JSONObject? = null,
    val errorCode: String? = null,
    val errorMessage: String? = null,
    val retryable: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("status", status)
        .apply {
            if (data != null) put("data", data)
            put("backend", backend.name)
            if (actionId != null) put("action_id", actionId)
            if (auditId != null) put("audit_id", auditId)
            if (redaction != null) put("redaction", redaction)
            if (errorCode != null) put("error", JSONObject()
                .put("code", errorCode)
                .put("message", errorMessage ?: errorCode)
                .put("retryable", retryable))
        }

    fun withAudit(id: String): BrokerResult = copy(auditId = id)

    companion object {
        fun success(data: JSONObject, backend: Backend, actionId: String? = null, redaction: JSONObject? = null) =
            BrokerResult("success", data, backend, actionId = actionId, redaction = redaction)

        fun failure(status: String, code: String, message: String, backend: Backend, retryable: Boolean = false) =
            BrokerResult(status, backend = backend, errorCode = code, errorMessage = message.take(512), retryable = retryable)
    }
}
