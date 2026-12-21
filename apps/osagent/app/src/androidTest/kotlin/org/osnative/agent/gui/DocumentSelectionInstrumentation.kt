package org.osnative.agent.gui

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import org.json.JSONObject
import org.osnative.agent.AgentApplication
import org.osnative.agent.broker.BrokerRequest
import org.osnative.agent.systemtools.OSDeviceToolExecutor
import org.osnative.agent.ui.TrustedActionCoordinator
import java.util.concurrent.TimeUnit

/** Component test only. The external driver operates the real owner picker. */
class DocumentSelectionInstrumentation : Instrumentation() {
    private var uri = ""
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        uri = arguments?.getString("uri").orEmpty()
        start()
    }
    override fun onStart() {
        val report = JSONObject().put("model_calls", 0)
        val resolver = targetContext.contentResolver
        val oldGrants = resolver.persistedUriPermissions.map { it.uri }.toSet()
        try {
            waitForIdleSync()
            val automation = getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
            automation.adoptShellPermissionIdentity("android.permission.WRITE_SECURE_SETTINGS")
            try {
                val key = android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                val previous = android.provider.Settings.Secure.getString(resolver, key).orEmpty()
                val component = "org.osnative.agent/org.osnative.agent.gui.AgentAccessibilityService"
                android.provider.Settings.Secure.putString(resolver, key, previous.split(':').filter { it != component }.joinToString(":"))
                Thread.sleep(250)
                android.provider.Settings.Secure.putString(resolver, key, previous)
                val deadline = System.nanoTime() + 5_000_000_000L
                while (AgentAccessibilityService.instance == null && System.nanoTime() < deadline) Thread.sleep(100)
            } finally { automation.dropShellPermissionIdentity() }
            val graph = (targetContext.applicationContext as AgentApplication).graph
            check(graph.store.sessions().length() == 0 && graph.store.monitors().isEmpty()) { "device_has_subject_state" }
            val executor = OSDeviceToolExecutor(targetContext, graph.artifacts) { false }
            if (uri.isNotEmpty()) {
                report.put("before", executor.execute("call_device_tool", BrokerRequest(
                    "osa_document_component_test", "known_uri_before_grant", "os.device_tools.call_device_tool.v1",
                    JSONObject().put("toolName", "upload_file").put("arguments", JSONObject()
                        .put("fileInfos", org.json.JSONArray().put(JSONObject().put("mediaUri", uri))))), null).toJson())
            }
            val pending = TrustedActionCoordinator.picker(targetContext, JSONObject()
                .put("operation", "file_pick").put("mime", "application/pdf")
                .put("session_id", "osa_document_component_test")
                .put("purpose", "Select access-audit.pdf for a document access component test."))
            val result = pending.second.get(120, TimeUnit.SECONDS)
            report.put("result", result)
            result.optJSONArray("resources")?.let { resources ->
                if (resources.length() > 0) {
                    val selected = Uri.parse(resources.getJSONObject(0).getString("resource_uri"))
                    val bytes = resolver.openInputStream(selected)!!.use { it.readBytes() }
                    report.put("selected_bytes", bytes.size).put("selected_text", String(bytes, Charsets.UTF_8))
                }
            }
            report.put("ok", true)
        } catch (error: Throwable) {
            report.put("ok", false).put("error", "${error.javaClass.simpleName}:${error.message}")
        } finally {
            TrustedActionCoordinator.cancelAll(reason = "component_test_finished")
            resolver.persistedUriPermissions.filter { it.uri !in oldGrants }.forEach {
                resolver.releasePersistableUriPermission(it.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            report.put("grants_restored", resolver.persistedUriPermissions.map { it.uri }.toSet() == oldGrants)
        }
        finish(if (report.optBoolean("ok")) Activity.RESULT_OK else Activity.RESULT_CANCELED,
            Bundle().apply { putString("document_selection_report", report.toString()) })
    }
}
