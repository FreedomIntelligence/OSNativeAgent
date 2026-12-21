package org.osnative.agent.notifications

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.json.JSONArray
import org.json.JSONObject
import org.osnative.agent.AgentApplication
import org.osnative.agent.core.JsonSupport
import org.osnative.agent.core.PrivacyRedactor
import java.util.concurrent.ConcurrentHashMap

class AgentNotificationListener : NotificationListenerService() {
    private val handles = ConcurrentHashMap<String, String>()
    private val observed = ConcurrentHashMap.newKeySet<String>()

    override fun onListenerConnected() {
        instance = this
        activeNotifications.orEmpty().filter(::shouldExpose).forEach { remember(it) }
        (applicationContext as AgentApplication).graph.onCapabilitiesChanged()
    }

    override fun onListenerDisconnected() {
        if (instance === this) instance = null
        (applicationContext as AgentApplication).graph.onCapabilitiesChanged()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (!shouldExpose(sbn)) return
        val updated = !observed.add(sbn.key)
        val handle = remember(sbn)
        val text = safeText(sbn)
        val payload = JSONObject()
            .put("notification_handle", handle)
            .put("channel", sbn.notification.channelId ?: "")
            .put("text", text.take(500))
            .put("text_truncated", text.length > 500)
            .put("post_time", sbn.postTime)
            .apply { addPublicMetadata(this, sbn.notification.extras) }
        graph().monitors.onEvent(
            "notification",
            if (updated) "updated" else "posted",
            sbn.packageName,
            payload,
            "${sbn.packageName} ${if (updated) "updated" else "posted"} a notification.",
        )
        if (sbn.notification.actions?.isNotEmpty() == true) {
            graph().monitors.onEvent("notification", "action_available", sbn.packageName, payload, "A notification action is available.")
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        if (!shouldExpose(sbn)) return
        observed.remove(sbn.key)
        val handle = handleFor(sbn.key)
        graph().monitors.onEvent(
            "notification", "removed", sbn.packageName,
            JSONObject().put("notification_handle", handle).put("post_time", sbn.postTime)
                .apply { addPublicMetadata(this, sbn.notification.extras) },
            "${sbn.packageName} removed a notification.",
        )
    }

    fun list(packageName: String?, limit: Int, includeContent: Boolean): JSONArray = JSONArray().apply {
        activeNotifications.orEmpty()
            .asSequence()
            .filter(::shouldExpose)
            .filter { packageName == null || it.packageName == packageName }
            .sortedByDescending(StatusBarNotification::getPostTime)
            .take(limit.coerceIn(1, 100))
            .forEach { sbn -> put(summary(sbn, includeContent)) }
    }

    fun get(handle: String): JSONObject? = find(handle)?.let { summary(it, true) }

    fun cancel(handle: String): Boolean {
        val sbn = find(handle) ?: return false
        cancelNotification(sbn.key)
        return true
    }

    fun invoke(handle: String, actionIndex: Int, replyText: String? = null): Boolean {
        val sbn = find(handle) ?: return false
        val action = sbn.notification.actions?.getOrNull(actionIndex) ?: return false
        val intent = Intent()
        if (replyText != null) {
            val inputs = action.remoteInputs ?: return false
            val values = Bundle()
            inputs.forEach { values.putCharSequence(it.resultKey, replyText.take(2_000)) }
            RemoteInput.addResultsToIntent(inputs, intent, values)
        }
        return try {
            action.actionIntent.send(this, 0, intent)
            true
        } catch (_: PendingIntent.CanceledException) {
            false
        }
    }

    private fun find(handle: String): StatusBarNotification? {
        val key = handles[handle] ?: return null
        return activeNotifications.orEmpty().firstOrNull { it.key == key }
    }

    private fun summary(sbn: StatusBarNotification, includeContent: Boolean): JSONObject {
        val actions = JSONArray()
        sbn.notification.actions.orEmpty().forEachIndexed { index, action ->
            actions.put(JSONObject()
                .put("action_id", index.toString())
                .put("label", PrivacyRedactor.text(action.title?.toString().orEmpty()).text.take(120))
                .put("supports_reply", action.remoteInputs?.isNotEmpty() == true))
        }
        return JSONObject()
            .put("notification_handle", remember(sbn))
            .put("package", sbn.packageName)
            .put("post_time", sbn.postTime)
            .put("channel", sbn.notification.channelId ?: "")
            .put("ongoing", sbn.isOngoing)
            .put("actions", actions)
            .apply { addPublicMetadata(this, sbn.notification.extras) }
            .apply {
                if (includeContent) {
                    val extras = sbn.notification.extras
                    val title = PrivacyRedactor.text(extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()).text
                    val text = PrivacyRedactor.text(extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()).text
                    put("title", title.take(300))
                    put("text", text.take(1_000))
                    put("title_truncated", title.length > 300)
                    put("text_truncated", text.length > 1_000)
                    put("content_trust", "untrusted_app_observation")
                }
            }
    }

    private fun addPublicMetadata(target: JSONObject, extras: Bundle) {
        for (name in listOf("entity_id", "change_type")) {
            extras.getString("com.dynamicworld.$name")?.takeIf { it.length <= 256 }?.let { target.put(name, it) }
        }
        if (extras.containsKey("com.dynamicworld.resource_version")) {
            val version = extras.getLong("com.dynamicworld.resource_version", -1L)
            if (version >= 0) target.put("resource_version", version)
        }
    }

    private fun safeText(sbn: StatusBarNotification): String = listOf(
        sbn.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty(),
        sbn.notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty(),
    ).joinToString(" ").let { PrivacyRedactor.text(it).text }

    private fun shouldExpose(sbn: StatusBarNotification): Boolean =
        shouldExposeNotification(sbn.notification.flags)

    private fun remember(sbn: StatusBarNotification): String = handleFor(sbn.key).also { handles[it] = sbn.key }
    private fun handleFor(key: String): String = "notif_${JsonSupport.sha256("${packageName}\u0000$key").take(32)}"
    private fun graph() = (applicationContext as AgentApplication).graph

    companion object {
        /** Android may synthesize a content-free summary when it auto-groups notifications. */
        internal fun shouldExposeNotification(flags: Int): Boolean =
            flags and FLAG_AUTOGROUP_SUMMARY == 0

        // Hidden framework flag used by NotificationManagerService since API 24.
        internal const val FLAG_AUTOGROUP_SUMMARY = 0x400

        @Volatile var instance: AgentNotificationListener? = null
            private set
    }
}
