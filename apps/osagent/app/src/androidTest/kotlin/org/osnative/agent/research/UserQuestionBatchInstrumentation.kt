package org.osnative.agent.research

import android.app.Activity
import android.app.Instrumentation
import android.app.UiAutomation
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.osnative.agent.ui.TrustedActionCoordinator
import java.util.concurrent.TimeUnit

/** Real shell bridge / pending future regression, with no model calls. */
class UserQuestionBatchInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }

    override fun onStart() {
        val report = JSONObject().put("model_calls", 0)
        var ownsState = false
        try {
            waitForIdleSync()
            check(TrustedActionCoordinator.pendingRequests().isEmpty()) { "device_has_pending_actions" }
            ownsState = true
            val denied = targetContext.contentResolver.call(Uri.parse(URI), "benchmark_pending_user_action", null, null)
            check(!JSONObject(requireNotNull(denied?.getString("result_json"))).getBoolean("ok")) {
                "app_uid_must_not_read_research_bridge"
            }
            TrustedActionCoordinator.attachExternalResponder(120_000)
            val tested = JSONArray()
            for (count in listOf(4, 8)) {
                val questions = JSONArray()
                repeat(count) { index -> questions.put(JSONObject().put("id", "q$index")
                    .put("question", "Question $index?").put("options", JSONArray().put(JSONObject().put("label", "Yes")))) }
                val (id, future) = TrustedActionCoordinator.question(targetContext, JSONObject().put("questions", questions))
                val pending = call("benchmark_pending_user_action")
                check(pending.getBoolean("ok") && pending.getString("request_id") == id)
                val surface = JSONObject(String(Base64.decode(pending.getString("surface_json_b64"), Base64.DEFAULT), Charsets.UTF_8))
                check(surface.getJSONArray("questions").length() == count) { "batch_was_truncated" }
                repeat(count) { check(surface.getJSONArray("questions").getJSONObject(it).getString("id") == "q$it") }
                val answers = JSONArray()
                repeat(count) { answers.put(JSONObject().put("id", "q$it").put("selected", JSONArray().put("Yes")).put("custom", "")) }
                val body = JSONObject().put("answers", answers)
                fun reply(result: JSONObject, digest: String = pending.getString("request_digest")) = call(
                    "benchmark_user_action_reply", "--extra request_id:s:$id --extra request_kind:s:question " +
                        "--extra request_digest:s:$digest --extra result_json_b64:s:" +
                        Base64.encodeToString(result.toString().toByteArray(Charsets.UTF_8), Base64.NO_WRAP))
                check(!reply(body, "0".repeat(64)).getBoolean("ok")) { "stale_digest_accepted" }
                val missing = JSONArray()
                repeat(count - 1) { missing.put(answers.getJSONObject(it)) }
                check(!reply(JSONObject().put("answers", missing)).getBoolean("ok")) { "partial_answers_accepted" }
                check(!future.isDone) { "invalid_reply_settled_request" }
                check(reply(body).getBoolean("reply_delivered"))
                check(future.get(5, TimeUnit.SECONDS).getJSONArray("answers").length() == count)
                check(!call("benchmark_pending_user_action").getBoolean("has_pending"))
                tested.put(count)
            }
            val (emptyId, _) = TrustedActionCoordinator.question(targetContext, JSONObject().put("questions", JSONArray()))
            check(!call("benchmark_pending_user_action").getBoolean("ok")) { "empty_batch_accepted" }
            TrustedActionCoordinator.cancel(emptyId, "component_test_complete")
            report.put("ok", true).put("batch_sizes", tested).put("complete_answers_required", true)
                .put("request_digest_checked", true).put("app_uid_rejected", true)
        } catch (error: Throwable) {
            report.put("ok", false).put("error", "${error.javaClass.simpleName}:${error.message}")
        } finally {
            if (ownsState) {
                TrustedActionCoordinator.cancelAll(targetContext, "component_test_complete")
                TrustedActionCoordinator.detachExternalResponder()
            }
        }
        finish(if (report.optBoolean("ok")) Activity.RESULT_OK else Activity.RESULT_CANCELED,
            Bundle().apply { putString("user_question_report", report.toString()) })
    }

    private fun call(method: String, extras: String = ""): JSONObject {
        val fd = getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
            .executeShellCommand("content call --uri $URI --method $method $extras")
        val output = ParcelFileDescriptor.AutoCloseInputStream(fd).bufferedReader().use { it.readText() }
        return JSONObject(output.substringAfter("result_json=").substringBeforeLast("}]"))
    }

    companion object { private const val URI = "content://org.osnative.agent.research.provider" }
}
