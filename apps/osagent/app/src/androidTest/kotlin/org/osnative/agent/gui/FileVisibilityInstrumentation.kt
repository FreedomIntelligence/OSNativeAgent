package org.osnative.agent.gui

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import org.osnative.agent.AgentApplication
import org.osnative.agent.broker.BrokerRequest
import org.osnative.agent.systemtools.OSDeviceToolExecutor

/** Read-only diagnostic: real file executor and provider visibility, no model or grants. */
class FileVisibilityInstrumentation : Instrumentation() {
    private var query = ""
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        query = arguments?.getString("query").orEmpty()
        start()
    }
    override fun onStart() {
        val report = JSONObject().put("model_calls", 0).put("query", query)
        try {
            waitForIdleSync()
            val graph = (targetContext.applicationContext as AgentApplication).graph
            check(graph.store.sessions().length() == 0 && graph.store.monitors().isEmpty()) {
                "device_has_active_subject_state"
            }
            val executor = OSDeviceToolExecutor(targetContext, graph.artifacts) { false }
            val request = BrokerRequest("osa_file_visibility_diagnostic", "read_only_search",
                "os.device_tools.call_device_tool.v1", JSONObject().put("toolName", "search_file")
                    .put("arguments", JSONObject().put("query", query)))
            report.put("executor_result", executor.execute("call_device_tool", request, null).toJson())
            val rows = JSONArray()
            targetContext.contentResolver.query(MediaStore.Files.getContentUri("external"),
                arrayOf("_id", "_display_name", "relative_path", "owner_package_name"),
                "_display_name LIKE ?", arrayOf("%$query%"), null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    rows.put(JSONObject().put("id", cursor.getLong(0)).put("name", cursor.getString(1))
                        .put("path", cursor.getString(2)).put("owner", cursor.getString(3)))
                }
            }
            report.put("app_visible_rows", rows).put("uid", android.os.Process.myUid())
                .put("all_files_access", android.os.Environment.isExternalStorageManager())
            finish(Activity.RESULT_OK, Bundle().apply { putString("file_visibility_report", report.toString()) })
        } catch (error: Throwable) {
            report.put("error", "${error.javaClass.simpleName}:${error.message}")
            finish(Activity.RESULT_CANCELED, Bundle().apply { putString("file_visibility_report", report.toString()) })
        }
    }
}
