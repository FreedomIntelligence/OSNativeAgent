package com.dynamicworld.sms.testing

import android.app.Activity
import android.app.Instrumentation
import android.app.UiAutomation
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.room.Room
import com.dynamicworld.sms.database.SmsDatabase
import com.dynamicworld.sms.EffectEmitter
import com.dynamicworld.sms.domain.MessageNetworkSnapshot
import com.dynamicworld.sms.domain.MessagingDomainService
import com.dynamicworld.sms.domain.SendMessageRequest
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/** Real Android connectivity and production service, with an isolated message DB. */
class SmsTransportInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }

    private fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(
        getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES).executeShellCommand(command)
    ).bufferedReader().use { it.readText().trim() }

    private fun waitNetwork(available: Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 15_000
        while (MessageNetworkSnapshot.read(targetContext).available != available && SystemClock.elapsedRealtime() < deadline) {
            SystemClock.sleep(100)
        }
        check(MessageNetworkSnapshot.read(targetContext).available == available) { "connectivity_not_settled:$available" }
    }

    override fun onStart() {
        val report = JSONObject().put("model_calls", 0).put("message_database", "isolated_in_memory")
        val wifi = shell("settings get global wifi_on") != "0"
        val data = shell("settings get global mobile_data") != "0"
        val db = Room.inMemoryDatabaseBuilder(targetContext, SmsDatabase::class.java).build()
        try {
            val first = EffectEmitter.incomingMessageContentIntent(targetContext, "+15550001111")
            val second = EffectEmitter.incomingMessageContentIntent(targetContext, "+15550002222")
            try {
                check(first != second) { "different_conversation_notifications_alias" }
                check(first == EffectEmitter.incomingMessageContentIntent(targetContext, "+15550001111"))
            } finally { first.cancel(); second.cancel() }
            runBlocking {
                val service = MessagingDomainService(targetContext, db)
                shell("svc wifi disable"); shell("svc data disable"); waitNetwork(false)
                val failed = service.sendMessage(SendMessageRequest(address = "15550001111", body = "Component transport check"), "probe_send", "component_test")
                check(failed.status == "failed" && failed.failureReason == "no_network")
                val same = service.sendMessage(SendMessageRequest(address = "15550001111", body = "Component transport check"), "probe_send", "component_test")
                check(same.duplicate && same.messageId == failed.messageId)
                shell("svc wifi enable"); shell("svc data enable"); waitNetwork(true)
                val sent = requireNotNull(service.retryMessage(failed.messageId, "probe_retry", "component_test"))
                check(sent.status == "sent" && sent.messageId == failed.messageId)
                val row = requireNotNull(db.messageDao().getByMessageId(failed.messageId))
                check(row.send_attempts == 2 && row.send_status == "sent")
                val audits = db.auditEventDao().getAll()
                check(audits.size == 2)
                val failedNetwork = JSONObject(audits.single { it.event_id == "probe_send" }.details).getJSONObject("network_observation")
                val sentNetwork = JSONObject(audits.single { it.event_id == "probe_retry" }.details).getJSONObject("network_observation")
                check(!failedNetwork.getBoolean("internet"))
                check(sentNetwork.getBoolean("internet") && sentNetwork.getBoolean("notSuspended"))
                report.put("checks", JSONArray(listOf("notification_pending_intents_are_conversation_scoped", "offline_failure", "idempotent_send", "online_retry_same_message", "two_attempts", "contemporaneous_network_audit")))
                    .put("network_observations", JSONArray(listOf(failedNetwork, sentNetwork))).put("passed", true)
            }
        } catch (error: Throwable) {
            report.put("passed", false).put("error", "${error.javaClass.simpleName}:${error.message}")
        } finally {
            db.close()
            shell("svc wifi ${if (wifi) "enable" else "disable"}")
            shell("svc data ${if (data) "enable" else "disable"}")
        }
        finish(if (report.optBoolean("passed")) Activity.RESULT_OK else Activity.RESULT_CANCELED,
            Bundle().apply { putString("contract_report", report.toString()) })
    }
}
