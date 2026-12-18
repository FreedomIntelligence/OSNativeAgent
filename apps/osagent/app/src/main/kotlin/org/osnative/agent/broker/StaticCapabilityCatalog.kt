package org.osnative.agent.broker

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject
import org.osnative.agent.core.JsonSupport
import org.osnative.agent.gui.AgentAccessibilityService
import org.osnative.agent.notifications.AgentNotificationListener
import org.osnative.agent.systemtools.OSDeviceToolContract

class StaticCapabilityCatalog(private val context: Context) {
    private data class Definition(
        val tool: String,
        val description: String,
        val backend: Backend,
        val sideEffect: SideEffect = SideEffect.READ_ONLY,
        val sensitivity: Set<String> = emptySet(),
        val userPresence: Boolean = false,
        val schema: JSONObject = JsonSupport.openObjectSchema(),
    )

    private val osDeviceContract = OSDeviceToolContract(context)
    private val definitions: List<Definition> = buildDefinitions().also { values ->
        require(values.map(Definition::tool).distinct().size == values.size) { "duplicate static tool name" }
    }

    fun descriptors(): List<CapabilityDescriptor> = definitions.map { definition ->
        val (availability, reason) = availability(definition.tool)
        CapabilityDescriptor(
            capabilityId = idFor(definition.tool),
            toolName = definition.tool,
            displayName = definition.tool.replace('_', ' '),
            description = definition.description,
            inputSchema = definition.schema,
            outputSchema = JsonSupport.openObjectSchema(),
            backend = definition.backend,
            availability = availability,
            unavailableReason = reason,
            sideEffect = definition.sideEffect,
            sensitivity = definition.sensitivity,
            requiresUserPresence = definition.userPresence,
        )
    }

    fun descriptor(capabilityId: String): CapabilityDescriptor? = descriptors().firstOrNull { it.capabilityId == capabilityId }

    private fun availability(tool: String): Pair<Availability, String?> = when {
        tool.startsWith("gui_") && AgentAccessibilityService.instance == null ->
            Availability.UNAVAILABLE to "ACCESSIBILITY_NOT_ENABLED"
        tool in NOTIFICATION_READER_TOOLS && AgentNotificationListener.instance == null ->
            Availability.UNAVAILABLE to "NOTIFICATION_ACCESS_NOT_ENABLED"
        tool == "system_location_get" && context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED ->
            Availability.USER_ACTION_REQUIRED to "LOCATION_PERMISSION_REQUIRED"
        tool == "system_phone_call" && context.checkSelfPermission(Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED ->
            Availability.USER_ACTION_REQUIRED to "CALL_PHONE_PERMISSION_REQUIRED"
        tool == "system_brightness_set" && !Settings.System.canWrite(context) ->
            Availability.USER_ACTION_REQUIRED to "WRITE_SETTINGS_ACCESS_REQUIRED"
        else -> Availability.AVAILABLE to null
    }

    private fun buildDefinitions(): List<Definition> = buildList {
        for (entry in osDeviceContract.entryList()) {
            add(def(
                entry.name,
                entry.description,
                if (entry.sideEffect == "mixed") Backend.OS_NATIVE_SYSTEM_API else Backend.ADAPTER_POLICY,
                when (entry.sideEffect) {
                    "none" -> SideEffect.READ_ONLY
                    "reversible" -> SideEffect.REVERSIBLE
                    else -> SideEffect.IRREVERSIBLE
                },
                if (entry.name == "call_device_tool") setOf("CALENDAR", "COMMUNICATION", "CONTACT", "USER_FILE", "USER_MEDIA") else emptySet(),
                false,
                entry.parameters,
            ))
        }
        addAll(readOnly(DEVICE_TOOLS, Backend.OS_NATIVE_SYSTEM_API, setOf("DEVICE_STATE")))
        add(def(
            "system_personal_profile_list",
            "List provisioned Personal Profile field names, sensitivity, source, and verification metadata without returning values.",
            Backend.ADAPTER_POLICY,
            sensitivity = setOf("PERSONAL_PROFILE"),
        ))
        add(def(
            "system_personal_profile_fill",
            "After exact trusted confirmation, fill selected Personal Profile values into fresh editable nodes in the named foreground App. First call system.personal_profile.list and copy its field_name values exactly into fields and bindings; UI labels are not profile keys. Raw values stay inside the Android Adapter and are not returned to the model.",
            Backend.OS_NATIVE_GUI,
            SideEffect.REVERSIBLE,
            setOf("PERSONAL_PROFILE", "SCREEN_CONTENT"),
            true,
            personalProfileFillSchema(),
        ))
        addAll(readOnly(NOTIFICATION_READ_TOOLS, Backend.OS_NATIVE_SYSTEM_API, setOf("NOTIFICATION")))
        add(def("system_notification_post", "Post a notification owned by the Agent package.", Backend.OS_NATIVE_SYSTEM_API, SideEffect.REVERSIBLE, schema = fields("title" to "string", "body" to "string")))
        add(def("system_notification_cancel", "Cancel an Agent-owned notification handle.", Backend.OS_NATIVE_SYSTEM_API, SideEffect.REVERSIBLE, schema = fields("notification_handle" to "string")))
        add(def("system_notification_shade_open", "Open Android's notification shade through Accessibility.", Backend.OS_NATIVE_GUI, SideEffect.REVERSIBLE))
        add(def("system_notification_action_invoke", "Invoke a currently exposed notification PendingIntent action after policy checks.", Backend.OS_NATIVE_SYSTEM_API, SideEffect.REVERSIBLE, setOf("COMMUNICATION"), true))
        add(def("system_notification_reply", "Reply through a notification RemoteInput action after trusted confirmation.", Backend.OS_NATIVE_SYSTEM_API, SideEffect.IRREVERSIBLE, setOf("COMMUNICATION"), true))

        for (tool in APP_INTENT_TOOLS) {
            val read = tool == "system_apps_list" || tool == "system_app_get"
            add(def(
                tool,
                INTENT_DESCRIPTIONS[tool] ?: "Use a bounded Android system Intent or installed application entry point.",
                if (read) Backend.OS_NATIVE_SYSTEM_API else Backend.OS_NATIVE_INTENT,
                if (read) SideEffect.READ_ONLY else SideEffect.REVERSIBLE,
                if (tool.contains("phone") || tool.contains("sms") || tool.contains("email")) setOf("COMMUNICATION") else emptySet(),
                tool == "system_phone_call",
                schemaFor(tool),
            ))
        }
        for (tool in FILE_TOOLS) {
            val imageLoad = tool == "system_image_load"
            add(def(
                tool,
                if (imageLoad) {
                    "Decode one Session-bound raster artifact handle into a bounded model image with its actual width, height, media type, and SHA-256."
                } else {
                    when (tool) {
                        "system_file_pick" -> "Ask the user to select a document in Android's system picker. Returns the actual URI grant and a usable file reference. This is user selection, not background search. Reuse existing access when sufficient."
                        "system_media_pick" -> "Ask the user to select one photo or video in the Android photo picker; this does not grant access to the entire photo library."
                        else -> "Open an existing Session-bound file artifact in its Android handler."
                    }
                },
                if (imageLoad) Backend.OS_NATIVE_SYSTEM_API else Backend.OS_NATIVE_INTENT,
                if (imageLoad) SideEffect.READ_ONLY else SideEffect.REVERSIBLE,
                setOf("USER_FILE"),
                !imageLoad,
                schemaFor(tool),
            ))
        }
        for (tool in CONTROL_TOOLS) add(def(tool, "Read or change a bounded public Android setting under current permission and user-presence rules.", Backend.OS_NATIVE_SYSTEM_API, if (tool.endsWith("_read")) SideEffect.READ_ONLY else SideEffect.REVERSIBLE, setOf("DEVICE_STATE"), tool.contains("clipboard") || tool.contains("lock"), schemaFor(tool)))
        for (tool in GUI_READ_TOOLS) add(def(tool, "Observe current UI through the user-enabled Android AccessibilityService; returned text and pixels are redacted and untrusted.", Backend.OS_NATIVE_GUI, SideEffect.READ_ONLY, setOf("SCREEN_CONTENT"), false, schemaFor(tool)))
        for (tool in GUI_ACTION_TOOLS) add(def(tool, when (tool) {
            "gui_click", "gui_click_node" -> "Click an observed node_handle or a unique matching UI control. A text label resolves to its clickable container. Use role/description/resource_id to disambiguate; coordinate tapping is also available."
            "gui_set_text" -> "Fill a current input using exactly one of text (literal value) or profile_field (saved field name from system_personal_profile_list). Use entries for several fields in one form. Omit mode or use replace for a batch or saved value; append is only for a single literal input. The implementation requests any needed user confirmation; do not ask the user to type. expected_package is required for saved values or a batch. Filling does not submit or pay."
            "gui_open_app" -> "Open an installed App and verify its actual foreground package. Existing launcher Activities are brought forward without clearing other Activities. Inspect foreground_verified before acting."
            "gui_scroll" -> "Scroll a freshly observed scrollable node using one of its available_scroll_directions. A boundary or rejected direction is reported without repeating the action; inspect the new observation before continuing."
            "gui_tap", "gui_swipe", "gui_drag" -> "Use physical screen pixels, the same coordinate space as node bounds. Screenshot image pixels must be converted with image_geometry: screen = crop origin + image coordinate * screen_pixels_per_image_pixel. Inspect the resulting screen before another action. Authentication and final payment confirmation remain user actions."
            else -> "Perform a bounded Accessibility action against the current package and fresh snapshot; authentication and final payment confirmation remain user actions."
        }, Backend.OS_NATIVE_GUI, SideEffect.REVERSIBLE, setOf("SCREEN_CONTENT"), false, schemaFor(tool)))
        for (tool in PRIVACY_TOOLS) add(def(tool, when (tool) {
            "privacy_permissions_status" -> "Read actual Android permissions and service registration for the Agent App. This snapshot does not establish access to a particular document or authorize a business action."
            "privacy_permissions_request" -> "Open the Agent permission dashboard for the user. Returns user_action_required; opening the dashboard does not grant permission. File access uses Android document selection when a new grant is needed."
            "privacy_redact_text" -> "Apply the Adapter's pattern-based text redaction and return detected classes. This is not a complete sensitive-data classifier or an authorization check."
            "privacy_redact_image" -> "Mask explicitly supplied rectangles in a Session image artifact. It does not automatically detect all sensitive content."
            "privacy_policy_explain" -> "Describe execution-path boundaries. This explanation is not a permission decision for a proposed call."
            "privacy_audit_query" -> "Read recent broker audit entries for this Session, bounded by limit. Records describe mediated calls, not all activity on the phone."
            else -> "Stop Agent execution and release this Session's artifacts. This does not revoke Android permissions or reverse completed App operations."
        }, Backend.ADAPTER_POLICY, if (tool.endsWith("_status") || tool.endsWith("_explain") || tool.endsWith("_query")) SideEffect.READ_ONLY else SideEffect.REVERSIBLE, setOf("POLICY"), tool.contains("request"), schemaFor(tool)))
        for (tool in SANDBOX_TOOLS) add(def(tool, "Process only explicitly supplied bounded artifacts in the Agent APK's isolated process; it has no Android capability authority or Internet.", Backend.ANDROID_ISOLATED_PROCESS, if (tool.contains("read") || tool.contains("list") || tool.contains("status")) SideEffect.READ_ONLY else SideEffect.REVERSIBLE, setOf("SANDBOX_ARTIFACT"), false, schemaFor(tool)))
    }

    private fun readOnly(tools: List<String>, backend: Backend, sensitivity: Set<String>) = tools.map {
        def(it, READ_DESCRIPTIONS[it] ?: "Read a minimized snapshot from a public Android system API.", backend, sensitivity = sensitivity, schema = schemaFor(it))
    }

    private fun def(
        tool: String,
        description: String,
        backend: Backend,
        sideEffect: SideEffect = SideEffect.READ_ONLY,
        sensitivity: Set<String> = emptySet(),
        userPresence: Boolean = false,
        schema: JSONObject = JsonSupport.openObjectSchema(),
    ) = Definition(tool, description, backend, sideEffect, sensitivity, userPresence, schema)

    companion object {
        val CONTROL_TOOL_NAMES = setOf(
            "os_search_tools", "os_call", "os_monitor_register", "os_monitor_remove",
            "os_monitor_list", "ask_user_question", "notify_user",
        )

        val DEVICE_TOOLS = listOf(
            "system_context_get", "system_device_get", "system_time_locale_get", "system_battery_get", "system_network_get",
            "system_power_thermal_get", "system_screen_get", "system_foreground_app_get", "system_audio_get",
            "system_storage_summary", "system_location_get", "system_permission_status",
        )
        val NOTIFICATION_READ_TOOLS = listOf("system_notifications_list", "system_notifications_get")
        val NOTIFICATION_READER_TOOLS = setOf(
            "system_notifications_list", "system_notifications_get", "system_notification_action_invoke",
            "system_notification_reply",
        )
        val APP_INTENT_TOOLS = listOf(
            "system_apps_list", "system_app_get", "system_app_open", "system_settings_open",
            "system_wifi_open_panel", "system_bluetooth_open_panel", "system_map_show", "system_browser_open",
            "system_email_compose", "system_sms_compose", "system_contact_compose", "system_calendar_event_compose",
            "system_phone_dial", "system_phone_call", "system_share_open", "system_alarm_timer_create",
        )
        val FILE_TOOLS = listOf("system_file_pick", "system_file_open", "system_media_pick", "system_image_load")
        val CONTROL_TOOLS = listOf("system_volume_set", "system_brightness_set", "system_clipboard_read", "system_clipboard_write", "system_device_wake", "system_device_lock")
        val GUI_READ_TOOLS = listOf("gui_observe", "gui_tree", "gui_find", "gui_wait_for", "gui_screenshot", "gui_screenshot_region", "gui_screenshot_node")
        val GUI_ACTION_TOOLS = listOf(
            "gui_click", "gui_click_node", "gui_long_click", "gui_set_text", "gui_clear", "gui_set_progress",
            "gui_scroll", "gui_tap", "gui_swipe", "gui_drag", "gui_back", "gui_home", "gui_recents", "gui_open_app",
        )
        val PRIVACY_TOOLS = listOf(
            "privacy_permissions_status", "privacy_permissions_request", "privacy_redact_text", "privacy_redact_image",
            "privacy_policy_explain", "privacy_audit_query", "privacy_emergency_stop",
        )
        val SANDBOX_TOOLS = listOf(
            "sandbox_compute", "sandbox_artifacts_write",
            "sandbox_artifacts_read", "sandbox_artifacts_list", "sandbox_dispose",
        )

        fun idFor(tool: String): String {
            if (tool in OSDeviceToolContract.ENTRY_TOOL_NAMES) return OSDeviceToolContract.capabilityId(tool)
            val first = tool.indexOf('_')
            if (first <= 0) return tool.replace('_', '.')
            val prefix = tool.substring(0, first)
            val rest = tool.substring(first + 1)
            val last = rest.lastIndexOf('_')
            return if (last <= 0) "$prefix.$rest" else "$prefix.${rest.substring(0, last)}.${rest.substring(last + 1)}"
        }

        private val READ_DESCRIPTIONS = mapOf(
            "system_context_get" to "Read one current OS context snapshot containing time/locale, foreground app, battery, network, and screen state.",
            "system_device_get" to "Read model, API level, build digest, and Agent version without hardware identifiers.",
            "system_time_locale_get" to "Read current time, time zone, locale, and 12/24-hour preference.",
            "system_battery_get" to "Read battery percentage, charging source, low state, and sample time.",
            "system_network_get" to "Read validated, metered network transports without SSID/BSSID.",
            "system_power_thermal_get" to "Read power-save and public thermal status.",
            "system_screen_get" to "Read interactive, keyguard, rotation, and display-size state.",
            "system_foreground_app_get" to "Read the current foreground package from user-enabled Accessibility.",
            "system_audio_get" to "Read bounded audio stream and ringer state.",
            "system_storage_summary" to "Read total and available application-storage volume bytes.",
            "system_location_get" to "Read a purpose-bound coarse/fine location subject to Android permission. max_age_ms=0 forces Android getCurrentLocation without cached fallback; a positive value accepts only fixes within that age.",
            "system_permission_status" to "Read runtime permission and special-access state without changing it.",
            "system_notifications_list" to "List minimized active notifications and opaque handles.",
            "system_notifications_get" to "Read one current notification by opaque handle with sensitive content redacted.",
        )

        private val INTENT_DESCRIPTIONS = mapOf(
            "system_apps_list" to "List Android-visible launchable applications dynamically; no package list is built into the Agent.",
            "system_app_get" to "Read current package label, version, install, and launchability state.",
            "system_app_open" to "Open one installed application or bounded deep link and verify its actual foreground package. Existing launcher Activities are brought forward without clearing other Activities. Success requires foreground_verified=true.",
            "system_settings_open" to "Open a public Android settings surface; the user completes changes.",
            "system_browser_open" to "Open an HTTPS URL in a user-visible browser.",
            "system_phone_dial" to "Open a bounded number in the dialer without placing a call.",
            "system_phone_call" to "Place a call only after CALL_PHONE permission and trusted confirmation.",
            "system_share_open" to "Open Android Sharesheet for bounded text or an opaque artifact handle.",
        )

        private fun schemaFor(tool: String): JSONObject = when (tool) {
            "system_file_pick" -> fields("purpose" to "string", optional = setOf("mime"), extra = mapOf("mime" to "string"))
            "system_media_pick" -> fields("purpose" to "string", optional = setOf("media_type"), extra = mapOf("media_type" to "string"))
            "system_file_open" -> fields("artifact_handle" to "string")
            "system_location_get" -> fields("purpose" to "string", "granularity" to "string", optional = setOf("granularity", "max_age_ms"), extra = mapOf("max_age_ms" to "integer"))
            "system_notifications_list" -> fields(optional = setOf("package", "limit", "include_content"), extra = mapOf("package" to "string", "limit" to "integer", "include_content" to "boolean"))
            "system_notifications_get" -> fields("notification_handle" to "string")
            "system_app_get", "system_app_open", "gui_open_app" -> fields("package" to "string", optional = setOf("deep_link"), extra = mapOf("deep_link" to "string"))
            "system_settings_open" -> fields(optional = setOf("page"), extra = mapOf("page" to "string"))
            "system_browser_open" -> fields("url" to "string")
            "system_map_show" -> fields(optional = setOf("query", "latitude", "longitude"), extra = mapOf("query" to "string", "latitude" to "number", "longitude" to "number"))
            "system_phone_dial", "system_phone_call" -> fields("number" to "string", optional = setOf("reason"), extra = mapOf("reason" to "string"))
            "system_sms_compose" -> fields(optional = setOf("address", "body"), extra = mapOf("address" to "string", "body" to "string"))
            "system_email_compose" -> fields(optional = setOf("to", "subject", "body"), extra = mapOf("to" to "string", "subject" to "string", "body" to "string"))
            "system_share_open" -> fields(optional = setOf("text", "artifact_handle", "target_package"), extra = mapOf("text" to "string", "artifact_handle" to "string", "target_package" to "string"))
            "system_image_load" -> fields("image_handle" to "string", optional = setOf("max_dimension"), extra = mapOf("max_dimension" to "integer"))
            "system_volume_set", "system_brightness_set" -> fields("percent" to "integer")
            "system_clipboard_write" -> fields("text" to "string", "purpose" to "string")
            "system_clipboard_read" -> fields("purpose" to "string")
            "gui_observe" -> fields(optional = setOf("expected_package", "max_nodes", "max_dimension", "include_tree", "screenshot"), extra = mapOf("expected_package" to "string", "max_nodes" to "integer", "max_dimension" to "integer", "include_tree" to "boolean", "screenshot" to "string"))
            "gui_tree" -> fields(optional = setOf("expected_package", "max_nodes"), extra = mapOf("expected_package" to "string", "max_nodes" to "integer"))
            "gui_screenshot" -> fields(optional = setOf("expected_package", "max_dimension"), extra = mapOf("expected_package" to "string", "max_dimension" to "integer"))
            "gui_find" -> selectorSchema()
            "gui_click" -> withObserveToggles(selectorSchema(mapOf("node_handle" to "string")))
            "gui_wait_for" -> selectorSchema(mapOf("timeout_ms" to "integer", "poll_interval_ms" to "integer"))
            "gui_click_node" -> withObserveToggles(fields("node_handle" to "string", optional = setOf("expected_package"), extra = mapOf("expected_package" to "string")))
            "gui_screenshot_node" -> fields("node_handle" to "string", optional = setOf("expected_package", "max_dimension"), extra = mapOf("expected_package" to "string", "max_dimension" to "integer"))
            "gui_screenshot_region" -> fields(
                optional = setOf("expected_package", "left", "top", "right", "bottom", "x", "y", "width", "height", "max_dimension"),
                extra = mapOf("expected_package" to "string", "left" to "integer", "top" to "integer", "right" to "integer", "bottom" to "integer", "x" to "integer", "y" to "integer", "width" to "integer", "height" to "integer", "max_dimension" to "integer"),
            )
            "gui_set_text" -> formFillSchema()
            "gui_clear" -> withObserveToggles(fields("node_handle" to "string", optional = setOf("expected_package"), extra = mapOf("expected_package" to "string")))
            "gui_set_progress" -> withObserveToggles(fields("node_handle" to "string", optional = setOf("expected_package", "value", "percent"), extra = mapOf("expected_package" to "string", "value" to "number", "percent" to "number")))
            "gui_scroll" -> withObserveToggles(selectorSchema(mapOf("node_handle" to "string", "direction" to "string"))).apply {
                getJSONObject("properties").getJSONObject("direction")
                    .put("enum", JSONArray(listOf("forward", "backward", "up", "down", "left", "right")))
                    .put("description", "Use a direction listed in the observed node's available_scroll_directions; default forward.")
            }
            "gui_long_click" -> withObserveToggles(selectorSchema(mapOf("node_handle" to "string", "x" to "number", "y" to "number", "duration_ms" to "integer")))
            "gui_tap" -> withObserveToggles(fields("x" to "number", "y" to "number", "expected_package" to "string"))
            "gui_back", "gui_home", "gui_recents" -> observeToggleSchema()
            "gui_swipe", "gui_drag" -> withObserveToggles(fields(
                "start_x" to "number", "start_y" to "number", "end_x" to "number", "end_y" to "number", "expected_package" to "string",
                optional = setOf("duration_ms"), extra = mapOf("duration_ms" to "integer"),
            ))
            "privacy_redact_text" -> fields("text" to "string", optional = setOf("policy"), extra = mapOf("policy" to "string"))
            "privacy_policy_explain" -> fields(optional = setOf("capability_id", "audit_id"), extra = mapOf("capability_id" to "string", "audit_id" to "string"))
            "privacy_audit_query" -> fields(optional = setOf("limit"), extra = mapOf("limit" to "integer"))
            else -> JsonSupport.openObjectSchema()
        }

        private fun personalProfileFillSchema(): JSONObject {
            val fieldArray = JSONObject()
                .put("type", "array")
                .put("items", JsonSupport.property("string"))
            val binding = JsonSupport.objectSchema(
                JSONObject()
                    .put("field_name", JsonSupport.property("string"))
                    .put("node_handle", JsonSupport.property("string")),
                JSONArray(listOf("field_name", "node_handle")),
            )
            val bindingArray = JSONObject()
                .put("type", "array")
                .put("items", binding)
            return JsonSupport.objectSchema(
                JSONObject()
                    .put("fields", fieldArray)
                    .put("purpose", JsonSupport.property("string"))
                    .put("destination_package", JsonSupport.property("string"))
                    .put("bindings", bindingArray),
                JSONArray(listOf("fields", "purpose", "destination_package", "bindings")),
            )
        }

        private fun fields(
            vararg requiredFields: Pair<String, String>,
            optional: Set<String> = emptySet(),
            extra: Map<String, String> = emptyMap(),
        ): JSONObject {
            val properties = JSONObject()
            val required = JSONArray()
            for ((name, type) in requiredFields) {
                properties.put(name, JsonSupport.property(type))
                if (name !in optional) required.put(name)
            }
            for ((name, type) in extra) properties.put(name, JsonSupport.property(type))
            return JsonSupport.objectSchema(properties, required)
        }

        private fun formFillSchema(): JSONObject {
            val schema = withObserveToggles(fields(extra = mapOf(
                "node_handle" to "string", "text" to "string", "profile_field" to "string",
                "expected_package" to "string", "mode" to "string", "purpose" to "string",
            )))
            schema.getJSONObject("properties").getJSONObject("mode")
                .put("enum", JSONArray(listOf("replace", "append")))
                .put("description", "Default replace. Batch entries and profile_field require replace; append is only for a single literal text input.")
            schema.getJSONObject("properties").put("entries", JSONObject()
                // The model tool adapter accepts a JSON Schema subset without
                // minItems/maxItems. FormFillPolicy enforces this bound on-device.
                .put("type", "array").put("description", "Provide 1 to 8 distinct field entries.")
                .put("items", fields("node_handle" to "string", extra = mapOf("text" to "string", "profile_field" to "string"))))
            return schema
        }

        private val OBSERVE_TOGGLES = mapOf("observe_tree" to "boolean", "observe_screenshot" to "boolean")

        private fun withObserveToggles(schema: JSONObject): JSONObject {
            val properties = schema.getJSONObject("properties")
            for ((name, type) in OBSERVE_TOGGLES) properties.put(name, JsonSupport.property(type))
            return schema
        }

        private fun observeToggleSchema(): JSONObject {
            val properties = JSONObject()
            for ((name, type) in OBSERVE_TOGGLES) properties.put(name, JsonSupport.property(type))
            return JsonSupport.objectSchema(properties, additionalProperties = true)
        }

        private fun selectorSchema(extraFields: Map<String, String> = emptyMap()): JSONObject = fields(
            optional = setOf("text", "description", "resource_id", "role", "expected_package", "clickable", "editable") + extraFields.keys,
            extra = mapOf(
                "text" to "string",
                "description" to "string",
                "resource_id" to "string",
                "role" to "string",
                "expected_package" to "string",
                "clickable" to "boolean",
                "editable" to "boolean",
            ) + extraFields,
        )
    }
}
