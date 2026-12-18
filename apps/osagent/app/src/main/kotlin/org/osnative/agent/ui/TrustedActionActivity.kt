package org.osnative.agent.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import org.osnative.agent.AgentApplication

class TrustedActionActivity : Activity() {
    private var requestId: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestId = intent.getStringExtra(EXTRA_REQUEST_ID).orEmpty()
        val request = TrustedActionCoordinator.resolve(requestId) ?: run { finish(); return }
        requestId = request.id
        when (request.kind) {
            "question" -> showQuestions(request.body)
            "confirmation" -> showConfirmation(request.body)
            "picker" -> {
                TrustedActionCoordinator.pickerSurfaceOpened(requestId)
                if (savedInstanceState?.getBoolean("picker_started") != true ||
                    savedInstanceState.getString("picker_request_id") != requestId) openPicker(request.body)
            }
            else -> finishCancelled("unknown trusted action")
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        recreate()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("picker_started", TrustedActionCoordinator.request(requestId)?.first == "picker")
        outState.putString("picker_request_id", requestId)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        if (!isChangingConfigurations) TrustedActionCoordinator.pickerSurfaceClosed(requestId)
        super.onDestroy()
    }

    private fun showConfirmation(body: JSONObject) {
        AlertDialog.Builder(this)
            .setTitle(body.optString("title", "Confirm Agent action"))
            .setMessage(body.optString("message", body.optString("summary", "Allow this action?")))
            .setPositiveButton(body.optString("approve_label", "Allow")) { _, _ -> finishResult(JSONObject().put("approved", true)) }
            .setNegativeButton("Cancel") { _, _ -> finishCancelled("user_cancelled") }
            .setOnCancelListener { finishCancelled("user_cancelled") }
            .show()
    }

    private fun showQuestions(body: JSONObject) {
        val questions = body.optJSONArray("questions") ?: JSONArray()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 40, 40, 40)
        }
        val controls = mutableListOf<Pair<JSONObject, Any>>()
        repeat(questions.length()) { index ->
            val question = questions.getJSONObject(index)
            root.addView(TextView(this).apply {
                text = question.optString("header").takeIf(String::isNotBlank)?.let { "$it\n${question.optString("question")}" } ?: question.optString("question")
                textSize = 18f
                setPadding(0, 24, 0, 12)
            })
            val options = question.optJSONArray("options") ?: JSONArray()
            if (question.optBoolean("multi_select", false)) {
                val boxes = mutableListOf<CheckBox>()
                repeat(options.length()) { optionIndex -> boxes += CheckBox(this).apply {
                    text = options.getJSONObject(optionIndex).optString("label")
                    root.addView(this)
                } }
                val custom = EditText(this).apply { hint = "Other (optional)"; root.addView(this) }
                controls += question to (boxes to custom)
            } else {
                val group = RadioGroup(this)
                repeat(options.length()) { optionIndex -> group.addView(RadioButton(this).apply {
                    text = options.getJSONObject(optionIndex).optString("label")
                    id = 10_000 + index * 100 + optionIndex
                }) }
                root.addView(group)
                val custom = EditText(this).apply { hint = "Other (optional)"; root.addView(this) }
                controls += question to (group to custom)
            }
        }
        val submit = Button(this).apply {
            text = "Submit"
            setOnClickListener {
                val answers = JSONArray()
                for ((question, control) in controls) {
                    val selected = JSONArray()
                    val custom: String
                    if (question.optBoolean("multi_select", false)) {
                        @Suppress("UNCHECKED_CAST") val pair = control as Pair<List<CheckBox>, EditText>
                        pair.first.filter(CheckBox::isChecked).forEach { selected.put(it.text.toString()) }
                        custom = pair.second.text.toString()
                    } else {
                        @Suppress("UNCHECKED_CAST") val pair = control as Pair<RadioGroup, EditText>
                        pair.first.findViewById<RadioButton>(pair.first.checkedRadioButtonId)?.let { selected.put(it.text.toString()) }
                        custom = pair.second.text.toString()
                    }
                    if (selected.length() == 0 && custom.isBlank()) return@setOnClickListener
                    answers.put(JSONObject().put("id", question.getString("id")).put("selected", selected).put("custom", custom))
                }
                finishResult(JSONObject().put("answers", answers))
            }
        }
        root.addView(submit, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun openPicker(body: JSONObject) {
        val operation = body.optString("operation", "file_pick")
        val intent = when (operation) {
            "media_pick" -> Intent(MediaStore.ACTION_PICK_IMAGES).setType(if (body.optString("media_type") == "video") "video/*" else "image/*")
            else -> Intent(Intent.ACTION_OPEN_DOCUMENT).setType(body.optString("mime", "*/*")).addCategory(Intent.CATEGORY_OPENABLE)
        }
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        runCatching { startActivityForResult(intent, REQUEST_PICKER) }.onFailure { finishCancelled("picker_unavailable") }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_PICKER || resultCode != RESULT_OK) { finishCancelled("user_cancelled"); return }
        val uris = mutableListOf<Uri>()
        data?.data?.let(uris::add)
        data?.clipData?.let { clip -> repeat(clip.itemCount) { uris += clip.getItemAt(it).uri } }
        val request = TrustedActionCoordinator.request(requestId)?.second ?: run { finish(); return }
        val sessionId = request.optString("session_id")
        val purpose = request.optString("purpose", "user selected artifact")
        val graph = (applicationContext as AgentApplication).graph
        val handles = JSONArray()
        val resources = JSONArray()
        val modes = (data?.flags ?: 0) and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        for (uri in uris.distinct().take(16)) {
            val persistAttempt = runCatching { contentResolver.takePersistableUriPermission(uri, modes and Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            val persisted = contentResolver.persistedUriPermissions.firstOrNull { it.uri == uri }
            val tree = DocumentsContract.isTreeUri(uri)
            val document = if (tree) DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri)) else uri
            var displayName = ""
            runCatching { contentResolver.query(document, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) displayName = it.getString(0).orEmpty()
            } }
            val mime = runCatching { contentResolver.getType(document) }.getOrNull() ?: "application/octet-stream"
            val readable = if (tree) modes and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0 else runCatching {
                contentResolver.openAssetFileDescriptor(uri, "r")?.use { true } ?: false
            }.getOrDefault(false)
            val resource = JSONObject().put("resource_uri", uri.toString()).put("display_name", displayName)
                .put("kind", if (tree) "directory" else "file").put("mime", mime).put("readable", readable)
                .put("returned_read_flag", modes and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
                .put("returned_write_flag", modes and Intent.FLAG_GRANT_WRITE_URI_PERMISSION != 0)
                .put("persisted_read", persisted?.isReadPermission == true)
                .put("persisted_write", persisted?.isWritePermission == true)
                .put("persistence", if (persisted != null) "persisted" else "temporary")
            if (persistAttempt.isFailure) resource.put("persistence_notice", "Android did not persist this grant; do not assume it survives process/device lifecycle changes")
            if (!tree && readable) {
                val handle = graph.artifacts.registerUri(sessionId, uri, mime, purpose).handle
                handles.put(handle)
                resource.put("artifact_handle", handle).put("url", "osa-artifact://$handle")
            }
            resources.put(resource)
        }
        finishResult(JSONObject().put("artifact_handles", handles).put("resources", resources).put("count", resources.length()))
    }

    override fun onBackPressed() = finishCancelled("user_cancelled")
    private fun finishResult(result: JSONObject) { TrustedActionCoordinator.settle(requestId, result); finish() }
    private fun finishCancelled(reason: String) { TrustedActionCoordinator.cancel(requestId, reason); finish() }

    companion object {
        const val EXTRA_REQUEST_ID = "request_id"
        private const val REQUEST_PICKER = 37002
    }
}
