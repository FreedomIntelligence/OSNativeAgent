package org.osnative.agent.gui

import android.app.Activity
import android.app.Instrumentation
import android.net.Uri
import android.os.Bundle
import org.json.JSONArray
import org.json.JSONObject
import org.osnative.agent.AgentApplication
import org.osnative.agent.broker.BrokerRequest
import org.osnative.agent.storage.SharedStorageAccess
import org.osnative.agent.storage.SharedStorageAccessException
import org.osnative.agent.systemtools.DocumentFileAccess
import org.osnative.agent.systemtools.OSDeviceToolExecutor
import java.io.File

/** Uses the ordinary App UID. Host changes Android app-op between phases, never here. */
class SharedFileAccessInstrumentation : Instrumentation() {
    private lateinit var args: Bundle
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); args = arguments ?: Bundle(); start() }

    override fun onStart() {
        val report = JSONObject().put("model_calls", 0).put("phase", args.getString("phase"))
        val session = "osa_shared_file_component_test"
        try {
            waitForIdleSync()
            val graph = (targetContext.applicationContext as AgentApplication).graph
            check(graph.store.sessions().length() == 0 && graph.store.monitors().isEmpty()) { "device_has_subject_state" }
            if (args.getString("phase") == "cleanup") {
                graph.artifacts.disposeAll(session)
                report.put("ok", true)
                finish(Activity.RESULT_OK, Bundle().apply { putString("shared_file_report", report.toString()) })
                return
            }
            val access = SharedStorageAccess(targetContext)
            val executor = OSDeviceToolExecutor(targetContext, graph.artifacts) { false }
            val file = File(requireNotNull(args.getString("path")))
            val uri = Uri.fromFile(file)
            val phase = args.getString("phase")
            val expectedGrant = phase in setOf("granted", "restored", "inspect")
            check(access.granted == expectedGrant) { "actual_android_grant_mismatch" }
            report.put("all_files_access", access.granted).put("uid", android.os.Process.myUid())
            fun call(name: String, arguments: JSONObject): JSONObject {
                val result = executor.execute("call_device_tool", BrokerRequest(session, "component_$name",
                    "os.device_tools.call_device_tool.v1", JSONObject().put("toolName", name).put("arguments", arguments)), null).toJson()
                report.put(name, result)
                return result
            }
            val search = DocumentFileAccess(targetContext).search(file.name)
            report.put("search", search)
            val items = search.getJSONArray("items")
            val matching = (0 until items.length()).map { items.getJSONObject(it) }
                .filter { it.optString("source") == "shared_storage_filesystem" && it.optString("fileName") == file.name }
            if (expectedGrant) {
                check(matching.isNotEmpty() == (args.getString("exists", "true") == "true")) { "fresh_search_mismatch" }
                if (phase != "inspect") {
                    val bytes = access.requireFile(uri).readBytes()
                    check(bytes.isNotEmpty())
                    report.put("bytes", bytes.size)
                    if (phase == "granted") {
                        // Test real executor registration and direct-source copy, not only helper methods.
                        val upload = call("upload_file", JSONObject().put("fileInfos", JSONArray().put(JSONObject().put("mediaUri", uri))))
                        fun find(value: Any, key: String): String? = when (value) {
                            is JSONObject -> value.optString(key).takeIf { it.isNotEmpty() }
                                ?: value.keys().asSequence().mapNotNull { find(value.get(it), key) }.firstOrNull()
                            is JSONArray -> (0 until value.length()).mapNotNull { find(value.get(it), key) }.firstOrNull()
                            else -> null
                        }
                        val handle = requireNotNull(find(upload, "artifactHandle")) { upload.toString() }
                        report.put("artifact_handle", handle)
                        check(graph.artifacts.read(session, handle, 4096).contentEquals(bytes))
                        val saved = call("save_file_to_file_manager", JSONObject().put("url", uri.toString())
                            .put("fileName", "shared-access-audit-copy").put("suffix", "pdf"))
                        val copy = Uri.parse(requireNotNull(find(saved, "uri")) { saved.toString() })
                        var secondCopy: Uri? = null
                        try {
                            check(targetContext.contentResolver.openInputStream(copy)!!.use { it.readBytes() }.contentEquals(bytes))
                            val duplicate = call("save_file_to_file_manager", JSONObject().put("url", "osa-artifact://$handle")
                                .put("fileName", "shared-access-audit-copy").put("suffix", "pdf"))
                            secondCopy = Uri.parse(requireNotNull(find(duplicate, "uri")) { duplicate.toString() })
                            check(secondCopy != copy)
                            targetContext.contentResolver.query(secondCopy, arrayOf("_display_name"), null, null, null)!!.use { cursor ->
                                check(cursor.moveToFirst())
                                check(cursor.getString(0) == find(duplicate, "fileName")) { "save_reported_wrong_filename" }
                            }
                            check(targetContext.contentResolver.openInputStream(secondCopy)!!.use { it.readBytes() }.contentEquals(bytes))
                            check(file.readBytes().contentEquals(bytes))
                            report.put("copy_bytes_equal", true).put("source_preserved", true).put("duplicate_name_matches_actual", true)
                        } finally {
                            targetContext.contentResolver.delete(copy, null, null)
                            secondCopy?.let { targetContext.contentResolver.delete(it, null, null) }
                        }
                    } else {
                        check(graph.artifacts.read(session, requireNotNull(args.getString("artifact")), 4096).contentEquals(bytes))
                        graph.artifacts.disposeAll(session)
                        report.put("artifact_restored", true)
                    }
                    val rejected = JSONArray()
                    for (path in listOf(File(targetContext.filesDir, "private.pdf"),
                            File("/storage/emulated/0/Android/data/other/private.pdf"),
                            File("/storage/emulated/0/Android/obb/other/private.pdf"),
                            File("/data/user/0/other/private.pdf"))) {
                        val result = call("upload_file", JSONObject().put("fileInfos", JSONArray().put(JSONObject().put("mediaUri", Uri.fromFile(path)))))
                        check(result.toString().contains("OUTSIDE_SHARED_STORAGE")) { "private_path_accepted:$result" }
                        rejected.put(path.path)
                    }
                    report.put("rejected_private_paths", rejected)
                }
            } else {
                check(matching.isEmpty())
                val result = call("upload_file", JSONObject().put("fileInfos", JSONArray().put(JSONObject().put("mediaUri", uri))))
                check(result.toString().contains("SHARED_STORAGE_ACCESS_REQUIRED")) { result.toString() }
                val deniedSave = call("save_file_to_file_manager", JSONObject().put("url", uri.toString())
                    .put("fileName", "shared-access-audit-denied").put("suffix", "pdf"))
                check(deniedSave.toString().contains("SHARED_STORAGE_ACCESS_REQUIRED"))
                if (phase == "revoked") {
                    try {
                        graph.artifacts.read(session, requireNotNull(args.getString("artifact")), 4096)
                        error("revoked_artifact_was_readable")
                    } catch (error: SharedStorageAccessException) {
                        check(error.code == "SHARED_STORAGE_ACCESS_REQUIRED")
                        report.put("old_artifact_denied", true)
                    }
                }
            }
            report.put("ok", true)
        } catch (error: Throwable) {
            report.put("ok", false).put("error", "${error.javaClass.simpleName}:${error.message}")
        }
        finish(if (report.optBoolean("ok")) Activity.RESULT_OK else Activity.RESULT_CANCELED,
            Bundle().apply { putString("shared_file_report", report.toString()) })
    }
}
