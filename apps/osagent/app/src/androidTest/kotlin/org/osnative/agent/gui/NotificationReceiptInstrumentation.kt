package org.osnative.agent.gui

import android.app.Activity
import android.app.Instrumentation
import android.app.NotificationManager
import android.os.Bundle
import org.json.JSONObject
import org.osnative.agent.AgentApplication
import org.osnative.agent.broker.BrokerRequest
import java.util.UUID

/** One real post/receipt/cancel cycle; no model, task execution, or state reset. */
class NotificationReceiptInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }
    override fun onStart() {
        waitForIdleSync()
        val report = JSONObject().put("model_calls", 0)
        val graph = (targetContext.applicationContext as AgentApplication).graph
        val session = "osa_notification_component_${UUID.randomUUID()}"
        val call = "notification_component_${UUID.randomUUID()}"
        val body = "Notification delivery component check"
        val manager = targetContext.getSystemService(NotificationManager::class.java)
        var handle: String? = null
        var error: Throwable? = null
        try {
            check(!graph.secure.agentEnabled && graph.store.sessions().length() == 0 && graph.store.monitors().isEmpty())
            val result = graph.system.execute("system_notification_post", BrokerRequest(session, call,
                "component_notification", JSONObject().put("body", body)), null)
            handle = result.data?.optString("notification_handle")?.takeIf { it.isNotEmpty() }
            report.put("result", result.toJson())
            check(result.status == "success")
            val receipt = requireNotNull(result.data).getJSONObject("delivery")
            check(receipt.getBoolean("observed") && receipt.getBoolean("submitted"))
            check(receipt.getString("text") == body && receipt.getLong("posted_at_ms") > 0)
            check(manager.activeNotifications.count { it.tag == "session:$session" } == 1)
        } catch (caught: Throwable) { error = caught }
        finally {
            if (handle != null) graph.system.execute("system_notification_cancel", BrokerRequest(session,
                "cancel_$call", "component_notification", JSONObject().put("notification_handle", handle)), null)
            manager.cancel("session:$session", call.hashCode() and 0x7fffffff)
        }
        report.put("ok", error == null)
        error?.let { report.put("error", "${it.javaClass.simpleName}:${it.message}") }
        finish(if (error == null) Activity.RESULT_OK else Activity.RESULT_CANCELED,
            Bundle().apply { putString("notification_receipt_report", report.toString()) })
    }
}
