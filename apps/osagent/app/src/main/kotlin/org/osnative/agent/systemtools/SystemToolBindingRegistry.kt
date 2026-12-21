package org.osnative.agent.systemtools

import android.content.Context
import android.net.Uri
import android.os.Bundle
import org.json.JSONObject
import org.osnative.agent.broker.Backend

/**
 * Explicit bindings for OS-owned apps.
 *
 * The compatibility schema remains in the Agent; an app owns its domain state, launcher UI,
 * scheduling and notifications. Only allowlisted schema method names cross this boundary.
 */
class SystemToolBindingRegistry(private val context: Context) {
    fun execute(
        toolName: String,
        arguments: JSONObject,
        actionId: String?,
        beforeCall: (() -> Unit)? = null,
    ): BoundToolResult? {
        val binding = BINDINGS[toolName] ?: return null
        val provider = context.packageManager.resolveContentProvider(binding.authority, 0)
            ?: throw OSSystemAccessException(
                "unavailable",
                "OS_APP_NOT_INSTALLED",
                "Install ${binding.packageName} to use $toolName",
                Backend.OS_APP_BINDING,
            )
        if (provider.packageName != binding.packageName) {
            throw OSSystemAccessException(
                "unavailable",
                "OS_APP_BINDING_MISMATCH",
                "${binding.authority} is not owned by ${binding.packageName}",
                Backend.OS_APP_BINDING,
            )
        }
        beforeCall?.invoke()

        val reply = try {
            context.contentResolver.call(
                Uri.parse("content://${binding.authority}"),
                toolName,
                actionId,
                Bundle().apply {
                    putString(ARGUMENTS_JSON, arguments.toString())
                    actionId?.let { putString(ACTION_ID, it) }
                },
            )
        } catch (error: SecurityException) {
            throw OSSystemAccessException(
                "denied",
                "OS_APP_PERMISSION_DENIED",
                error.message ?: "Android denied access to ${binding.packageName}",
                Backend.OS_APP_BINDING,
            )
        } ?: throw OSSystemAccessException(
            "failed",
            "OS_APP_EMPTY_RESPONSE",
            "${binding.packageName} returned no response for $toolName",
            Backend.OS_APP_BINDING,
        )

        return when (reply.getString(STATUS)) {
            STATUS_OK -> {
                val raw = reply.getString(RESULT_JSON)
                    ?: throw OSSystemAccessException(
                        "failed",
                        "OS_APP_INVALID_RESPONSE",
                        "$toolName omitted result_json",
                        Backend.OS_APP_BINDING,
                    )
                val result = runCatching { JSONObject(raw) }.getOrElse {
                    throw OSSystemAccessException(
                        "failed",
                        "OS_APP_INVALID_RESPONSE",
                        "$toolName returned invalid result_json",
                        Backend.OS_APP_BINDING,
                    )
                }
                BoundToolResult(result, false, Backend.OS_APP_BINDING, binding.packageName)
            }
            STATUS_NO_DATA -> BoundToolResult(null, true, Backend.OS_APP_BINDING, binding.packageName)
            STATUS_UNAVAILABLE -> throw remoteError(reply, "unavailable")
            STATUS_USER_ACTION_REQUIRED -> throw remoteError(reply, "user_action_required")
            STATUS_FAILED -> throw remoteError(reply, "failed")
            else -> throw OSSystemAccessException(
                "failed",
                "OS_APP_INVALID_RESPONSE",
                "$toolName returned an unknown status",
                Backend.OS_APP_BINDING,
            )
        }
    }

    private fun remoteError(reply: Bundle, status: String) = OSSystemAccessException(
        status,
        reply.getString(ERROR_CODE) ?: "OS_APP_FAILURE",
        reply.getString(ERROR_MESSAGE) ?: "OS app binding failed",
        Backend.OS_APP_BINDING,
    )

    private data class Binding(val authority: String, val packageName: String)

    companion object {
        private const val ALARM_AUTHORITY = "org.osnative.alarm.binding"
        private const val ALARM_PACKAGE = "org.osnative.alarm"
        private const val NOTES_AUTHORITY = "org.osnative.notes.binding"
        private const val NOTES_PACKAGE = "org.osnative.notes"
        private const val COLLECTIONS_AUTHORITY = "org.osnative.collections.binding"
        private const val COLLECTIONS_PACKAGE = "org.osnative.collections"
        private const val MESSAGES_AUTHORITY = "com.dynamicworld.sms.provider"
        private const val MESSAGES_PACKAGE = "com.dynamicworld.sms"
        private const val ARGUMENTS_JSON = "arguments_json"
        private const val ACTION_ID = "action_id"
        private const val STATUS = "status"
        private const val RESULT_JSON = "result_json"
        private const val ERROR_CODE = "error_code"
        private const val ERROR_MESSAGE = "error_message"
        private const val STATUS_OK = "ok"
        private const val STATUS_NO_DATA = "no_data"
        private const val STATUS_FAILED = "failed"
        private const val STATUS_UNAVAILABLE = "unavailable"
        private const val STATUS_USER_ACTION_REQUIRED = "user_action_required"

        private val alarm = Binding(ALARM_AUTHORITY, ALARM_PACKAGE)
        private val notes = Binding(NOTES_AUTHORITY, NOTES_PACKAGE)
        private val collections = Binding(COLLECTIONS_AUTHORITY, COLLECTIONS_PACKAGE)
        private val messages = Binding(MESSAGES_AUTHORITY, MESSAGES_PACKAGE)
        private val BINDINGS = mapOf(
            "create_alarm" to alarm,
            "search_alarm" to alarm,
            "modify_alarm" to alarm,
            "delete_alarm" to alarm,
            "add_collection" to collections,
            "query_collection" to collections,
            "delete_collection" to collections,
            "create_note" to notes,
            "search_notes" to notes,
            "modify_note" to notes,
            "search_message" to messages,
            "send_message" to messages,
        )
    }
}

data class BoundToolResult(
    val result: JSONObject?,
    val noData: Boolean,
    val backend: Backend,
    val providerPackage: String,
)
