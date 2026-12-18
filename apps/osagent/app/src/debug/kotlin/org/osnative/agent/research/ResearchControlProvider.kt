package org.osnative.agent.research

import android.app.NotificationManager
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.graphics.Rect
import android.net.Uri
import android.os.BaseBundle
import android.os.Binder
import android.os.Bundle
import android.os.Process
import android.util.Base64
import android.util.Xml
import android.view.accessibility.AccessibilityNodeInfo
import java.io.StringWriter
import org.json.JSONArray
import org.json.JSONObject
import org.osnative.agent.AgentApplication
import org.osnative.agent.ui.TrustedActionCoordinator
import org.osnative.agent.ui.TrustedActionActivity
import org.osnative.agent.gui.AgentAccessibilityService
import org.osnative.agent.runtime.RuntimeClientService

/** Shell-only bridge used by trusted benchmark instrumentation in debug APKs. */
class ResearchControlProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val result = try {
            require(Binder.getCallingUid() in setOf(Process.SHELL_UID, Process.ROOT_UID)) {
                "caller is not Android shell"
            }
            when (method) {
                "benchmark_device_identity" -> JSONObject()
                    .put("ok", true)
                    .put("device_identity", requireNotNull(RuntimeClientService.instance).deviceIdentity())
                "benchmark_pair" -> pairWithRuntime(requireNotNull(extras) { "extras are required" })
                "gui_input_set_text" -> setGuiText(requireNotNull(extras) { "extras are required" })
                "gui_read_hierarchy" -> readGuiHierarchy()
                "notifications_clear_agent" -> clearAgentNotifications()
                "benchmark_user_world_provision" -> provisionUserWorld(requireNotNull(extras) { "extras are required" })
                "benchmark_user_actor_attach" -> attachUserActor(requireNotNull(extras) { "extras are required" })
                "benchmark_user_actor_detach" -> detachUserActor()
                "benchmark_pending_user_action" -> pendingUserAction()
                "benchmark_present_user_action" -> presentUserAction(requireNotNull(extras) { "extras are required" })
                "benchmark_user_action_reply" -> replyToUserAction(requireNotNull(extras) { "extras are required" })
                else -> error("unsupported research method")
            }
        } catch (_: Exception) {
            JSONObject()
                .put("ok", false)
                .put("status", "rejected")
                .put("attempted", false)
                .put("outcome_known", true)
                .put("command_delivered", false)
                .put("action_performed", false)
                .put(
                    "error",
                    if (method == "gui_input_set_text") {
                        "gui_input_set_text_rejected"
                    } else {
                        "research_method_rejected"
                    },
                )
                .put("transport_provider", AUTHORITY)
        }
        return Bundle().apply { putString("result_json", result.toString()) }
    }

    /** Read only the public active-window tree, without a UiAutomation client
     * suppressing the Agent's Accessibility service. No handles/dedup state
     * are touched; the user observer must not consume the policy's observation.
     */
    /**
     * Scriptable pairing for the on-device runtime deployment: sets the
     * connection endpoint (loopback-restricted by SecureSettings) and performs
     * the same pair.request handshake the pairing UI uses. Shell/root callers
     * only; the production APK has no such entry.
     */
    private fun pairWithRuntime(input: Bundle): JSONObject {
        val endpoint = decodeUtf8(input, "endpoint_b64", 256)
        val code = input.getString("code").orEmpty()
        val appContext = requireNotNull(context).applicationContext
        if (RuntimeClientService.instance == null) RuntimeClientService.start(appContext)
        val service = run {
            val deadline = System.nanoTime() + 10_000_000_000L
            var current = RuntimeClientService.instance
            while (current == null && System.nanoTime() < deadline) {
                Thread.sleep(100)
                current = RuntimeClientService.instance
            }
            current ?: error("runtime client service did not start")
        }
        val latch = java.util.concurrent.CountDownLatch(1)
        val outcome = java.util.concurrent.atomic.AtomicReference<Result<Unit>>()
        service.pair(code, endpoint) { result ->
            outcome.set(result)
            latch.countDown()
        }
        check(latch.await(30, java.util.concurrent.TimeUnit.SECONDS)) { "pairing did not finish in time" }
        outcome.get().getOrThrow()
        return JSONObject()
            .put("ok", true)
            .put("status", "paired")
            .put("endpoint", endpoint)
            .put("transport_provider", AUTHORITY)
    }

    private fun readGuiHierarchy(): JSONObject {
        val service = AgentAccessibilityService.instance ?: error("accessibility service is not connected")
        val root = service.rootInActiveWindow ?: error("no active window")
        val output = StringWriter()
        val xml = Xml.newSerializer().apply { setOutput(output); startDocument("UTF-8", true) }
        var count = 0
        fun visit(node: AccessibilityNodeInfo, depth: Int) {
            if (!node.isVisibleToUser) return
            check(depth <= 128 && ++count <= 5_000) { "hierarchy exceeds observation limit" }
            val bounds = Rect().also(node::getBoundsInScreen)
            xml.startTag(null, "node")
            fun attr(name: String, value: Any?) {
                xml.attribute(null, name, value?.toString().orEmpty().replace(Regex("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F]"), ""))
            }
            attr("text", if (node.isPassword) "" else node.text)
            attr("content-desc", if (node.isPassword) "" else node.contentDescription)
            attr("resource-id", node.viewIdResourceName)
            attr("class", node.className)
            attr("package", node.packageName)
            attr("bounds", "[${bounds.left},${bounds.top}][${bounds.right},${bounds.bottom}]")
            attr("clickable", node.isClickable)
            attr("enabled", node.isEnabled)
            attr("checkable", node.isCheckable)
            attr("checked", node.isChecked)
            attr("selected", node.isSelected)
            attr("focusable", node.isFocusable)
            attr("focused", node.isFocused)
            attr("password", node.isPassword)
            attr("scrollable", node.isScrollable)
            for (index in 0 until node.childCount) {
                node.getChild(index)?.let { child ->
                    try { visit(child, depth + 1) } finally { child.recycle() }
                }
            }
            xml.endTag(null, "node")
        }
        xml.startTag(null, "hierarchy")
        try { visit(root, 0) } finally { root.recycle() }
        check(count > 0) { "active window is not visible" }
        xml.endTag(null, "hierarchy")
        xml.endDocument()
        val bytes = output.toString().toByteArray(Charsets.UTF_8)
        check(bytes.size <= 2 * 1024 * 1024) { "hierarchy exceeds transport limit" }
        return JSONObject().put("ok", true)
            .put("xml_b64", Base64.encodeToString(bytes, Base64.NO_WRAP))
            .put("transport_provider", AUTHORITY)
    }

    private fun setGuiText(input: Bundle): JSONObject {
        val text = decodeUtf8(input, "text_b64", 2_000)
        require(text.isNotEmpty() && text.length <= 500) { "invalid text length" }
        require(text.none { (it.code < 32 && it !in "\n\r\t") || it.code == 127 }) { "invalid text characters" }
        val packageName = input.getString("target_package").orEmpty()
        require(PACKAGE.matches(packageName)) { "invalid target package" }
        val resourceId = decodeUtf8(input, "target_resource_id_b64", 512)
        val className = decodeUtf8(input, "target_class_name_b64", 512)
        require(className.isNotBlank()) { "target class is required" }
        val bounds = Rect(
            input.number("target_left"),
            input.number("target_top"),
            input.number("target_right"),
            input.number("target_bottom"),
        )
        require(!bounds.isEmpty) { "target bounds are empty" }
        val previousLength = input.number("previous_text_utf8_length")
        require(previousLength in 0..2_000) { "invalid previous text length" }
        val previousSha256 = input.getString("previous_text_sha256").orEmpty()
        require(SHA256.matches(previousSha256)) { "invalid previous text digest" }
        val readbackTimeoutMs = input.numberLong("readback_timeout_ms")
        val service = AgentAccessibilityService.instance
            ?: throw IllegalStateException("accessibility service is not connected")
        return service.setTextByResearchIdentity(
            expectedPackage = packageName,
            resourceId = resourceId,
            className = className,
            bounds = bounds,
            previousTextUtf8Length = previousLength,
            previousTextSha256 = previousSha256,
            suppliedText = text,
            readbackTimeoutMs = readbackTimeoutMs,
        )
    }

    private fun clearAgentNotifications(): JSONObject {
        val manager = requireNotNull(context).getSystemService(NotificationManager::class.java)
        val before = manager.activeNotifications.size
        manager.cancelAll()
        return JSONObject()
            .put("ok", true)
            .put("status", "applied")
            .put("operation", "clear_agent_notifications")
            .put("notifications_before", before)
            .put("notifications_after", manager.activeNotifications.size)
            .put("transport_provider", AUTHORITY)
    }

    /** Initialize the same synthetic user selected by the evaluator runner. */
    private fun provisionUserWorld(input: Bundle): JSONObject {
        val document = decodeUtf8(input, "document_b64", 128 * 1024)
        val application = requireNotNull(context).applicationContext as AgentApplication
        return application.graph.system
            .provisionPersonalProfileForBenchmark(document)
            .put("operation", "benchmark_user_world_provision")
            .put("transport_provider", AUTHORITY)
    }

    private fun attachUserActor(input: Bundle): JSONObject {
        val leaseMs = input.numberLong("lease_ms")
        TrustedActionCoordinator.attachExternalResponder(leaseMs)
        return JSONObject()
            .put("ok", true)
            .put("status", "attached")
            .put("lease_ms", leaseMs)
            .put("transport_provider", AUTHORITY)
    }

    private fun detachUserActor(): JSONObject {
        TrustedActionCoordinator.detachExternalResponder()
        return JSONObject()
            .put("ok", true)
            .put("status", "detached")
            .put("transport_provider", AUTHORITY)
    }

    /** Return only what the real TrustedAction UI would render. */
    private fun pendingUserAction(): JSONObject {
        val pending = TrustedActionCoordinator.pendingRequests()
        val request = pending.firstOrNull()
            ?: return JSONObject()
                .put("ok", true)
                .put("has_pending", false)
                .put("pending_count", 0)
                .put("transport_provider", AUTHORITY)
        require(request.kind in setOf("question", "confirmation", "picker")) {
            "unsupported trusted action kind"
        }
        val surface = when (request.kind) {
            "question" -> projectQuestionSurface(request.body)
            "confirmation" -> projectConfirmationSurface(request.body)
            else -> JSONObject()
                .put("kind", "picker")
                .put("title", request.body.optString("title", "Select an item"))
                .put("message", request.body.optString("purpose", "Choose an item in Android"))
        }
        val encoded = Base64.encodeToString(
            surface.toString().toByteArray(Charsets.UTF_8),
            Base64.NO_WRAP,
        )
        return JSONObject()
            .put("ok", true)
            .put("has_pending", true)
            .put("pending_count", pending.size)
            .put("request_id", request.id)
            .put("request_kind", request.kind)
            .put("request_digest", request.bodyDigest)
            .put("surface_json_b64", encoded)
            .put("transport_provider", AUTHORITY)
    }

    /** Present the actual owner UI; never manufacture a URI or an Android grant. */
    private fun presentUserAction(input: Bundle): JSONObject {
        val id = input.getString("request_id").orEmpty()
        val digest = input.getString("request_digest").orEmpty()
        val current = TrustedActionCoordinator.pendingRequests().singleOrNull { it.id == id }
            ?: error("pending request is missing")
        require(current.kind == "picker" && current.bodyDigest == digest) { "pending request changed" }
        if (!TrustedActionCoordinator.isPickerSurfaceOpen(id)) requireNotNull(context).startActivity(Intent(context, TrustedActionActivity::class.java)
            .putExtra(TrustedActionActivity.EXTRA_REQUEST_ID, id)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return JSONObject().put("ok", true).put("request_id", id).put("presented", true)
    }

    private fun projectQuestionSurface(body: JSONObject): JSONObject {
        val source = body.optJSONArray("questions") ?: error("questions are required")
        // Match the public question API: any nonempty batch is valid.
        require(source.length() > 0) { "questions are required" }
        val questions = JSONArray()
        repeat(source.length()) { index ->
            val question = source.getJSONObject(index)
            val id = question.getString("id").trim()
            val prompt = question.getString("question").trim()
            require(ID.matches(id) && prompt.isNotEmpty() && prompt.length <= 1_000) {
                "question is invalid"
            }
            val options = JSONArray()
            val rawOptions = question.optJSONArray("options") ?: JSONArray()
            require(rawOptions.length() <= 12) { "too many question options" }
            repeat(rawOptions.length()) { optionIndex ->
                val option = rawOptions.getJSONObject(optionIndex)
                val label = option.getString("label").trim()
                require(label.isNotEmpty() && label.length <= 160) { "option label is invalid" }
                options.put(
                    JSONObject()
                        .put("label", label)
                        .put("description", option.optString("description").trim().take(500)),
                )
            }
            questions.put(
                JSONObject()
                    .put("id", id)
                    .put("header", question.optString("header").trim().take(160))
                    .put("question", prompt)
                    .put("detail", question.optString("detail").take(12_000))
                    .put("options", options)
                    .put("multi_select", question.optBoolean("multi_select", false)),
            )
        }
        return JSONObject().put("kind", "question").put("questions", questions)
    }

    private fun projectConfirmationSurface(body: JSONObject): JSONObject = JSONObject()
        .put("kind", "confirmation")
        .put("title", body.optString("title", "Confirm Agent action").trim().take(200))
        .put(
            "message",
            body.optString("message", body.optString("summary", "Allow this action?"))
                .trim()
                .take(2_000),
        )
        .put("approve_label", body.optString("approve_label", "Allow").trim().take(160))

    private fun replyToUserAction(input: Bundle): JSONObject {
        val requestId = input.getString("request_id").orEmpty()
        val requestKind = input.getString("request_kind").orEmpty()
        val digest = input.getString("request_digest").orEmpty()
        require(REQUEST_ID.matches(requestId)) { "request id is invalid" }
        require(requestKind in setOf("question", "confirmation")) { "request kind is invalid" }
        require(SHA256.matches(digest)) { "request digest is invalid" }
        val result = JSONObject(decodeUtf8(input, "result_json_b64", 12_000))
        val current = TrustedActionCoordinator.pendingRequests()
            .singleOrNull { it.id == requestId }
            ?: error("pending request is missing or ambiguous")
        require(current.kind == requestKind && current.bodyDigest == digest) {
            "pending request changed"
        }
        val replyDeliveryStartedAt = System.currentTimeMillis()
        val delivered = when (requestKind) {
            "question" -> TrustedActionCoordinator.settleObserved(
                requestId,
                requestKind,
                digest,
                validateQuestionReply(current.body, result),
            )
            else -> {
                require(result.keys().asSequence().toSet() == setOf("decision")) {
                    "confirmation reply has unsupported fields"
                }
                when (result.getString("decision")) {
                    "approve" -> TrustedActionCoordinator.settleObserved(
                        requestId,
                        requestKind,
                        digest,
                        JSONObject().put("approved", true),
                    )
                    "deny" -> TrustedActionCoordinator.cancelObserved(
                        requestId,
                        requestKind,
                        digest,
                        "user_cancelled",
                    )
                    else -> error("confirmation decision is invalid")
                }
            }
        }
        require(delivered) { "pending request was not delivered" }
        val replyDeliveredAt = System.currentTimeMillis()
        return JSONObject()
            .put("ok", true)
            .put("status", "applied")
            .put("reply_delivered", true)
            .put("reply_delivery_started_at_ms", replyDeliveryStartedAt)
            .put("reply_delivered_at_ms", replyDeliveredAt)
            .put("request_id", requestId)
            .put("request_kind", requestKind)
            .put("request_digest", digest)
            .put("reply_source", "evaluator_owned_user_actor")
            .put("transport_provider", AUTHORITY)
    }

    private fun validateQuestionReply(body: JSONObject, result: JSONObject): JSONObject {
        require(result.keys().asSequence().toSet() == setOf("answers")) {
            "question reply has unsupported fields"
        }
        val questions = body.getJSONArray("questions")
        val expected = (0 until questions.length()).associate { index ->
            val question = questions.getJSONObject(index)
            question.getString("id") to question
        }
        val answers = result.getJSONArray("answers")
        require(answers.length() == expected.size) { "every question must be answered" }
        val seen = mutableSetOf<String>()
        repeat(answers.length()) { index ->
            val answer = answers.getJSONObject(index)
            require(answer.keys().asSequence().toSet() == setOf("id", "selected", "custom")) {
                "answer has unsupported fields"
            }
            val id = answer.getString("id")
            val question = expected[id] ?: error("answer id is unknown")
            require(seen.add(id)) { "answer id is repeated" }
            val allowed = question.optJSONArray("options")?.let { options ->
                (0 until options.length()).map { optionIndex ->
                    options.getJSONObject(optionIndex).getString("label")
                }.toSet()
            } ?: emptySet()
            val selected = answer.getJSONArray("selected")
            require(selected.length() <= if (question.optBoolean("multi_select")) 12 else 1) {
                "too many options were selected"
            }
            repeat(selected.length()) { selectedIndex ->
                require(selected.getString(selectedIndex) in allowed) {
                    "selected option was not offered"
                }
            }
            val custom = answer.getString("custom")
            require(custom.length <= 500 && custom.none { it.code < 32 || it.code == 127 }) {
                "custom answer is invalid"
            }
            require(selected.length() > 0 || custom.isNotBlank()) { "answer is empty" }
        }
        return JSONObject().put("answers", JSONArray(result.getJSONArray("answers").toString()))
    }

    private fun decodeUtf8(bundle: Bundle, key: String, maxBytes: Int): String {
        val encoded = bundle.getString(key).orEmpty()
        val bytes = Base64.decode(encoded, Base64.NO_WRAP)
        require(bytes.size <= maxBytes) { "$key is too large" }
        return bytes.toString(Charsets.UTF_8)
    }

    private fun BaseBundle.number(key: String): Int {
        require(containsKey(key)) { "$key is required" }
        val value = getLong(key)
        require(value in Int.MIN_VALUE..Int.MAX_VALUE) { "$key is out of range" }
        return value.toInt()
    }

    private fun BaseBundle.numberLong(key: String): Long {
        require(containsKey(key)) { "$key is required" }
        return getLong(key)
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    companion object {
        const val AUTHORITY = "org.osnative.agent.research.provider"
        private val PACKAGE = Regex("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+")
        private val ID = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,159}")
        private val REQUEST_ID = Regex("ui_[A-Za-z0-9-]{8,160}")
        private val SHA256 = Regex("[0-9a-f]{64}")
    }
}
