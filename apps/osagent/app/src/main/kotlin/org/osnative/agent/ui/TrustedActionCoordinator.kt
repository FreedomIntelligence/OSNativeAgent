package org.osnative.agent.ui

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import org.osnative.agent.core.JsonSupport
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

object TrustedActionCoordinator {
    data class ResolvedRequest(val id: String, val kind: String, val body: JSONObject)
    data class PendingRequest(
        val id: String,
        val kind: String,
        val body: JSONObject,
        val bodyDigest: String,
        val sequence: Long,
    )
    private data class Pending(
        val kind: String,
        val body: JSONObject,
        val future: CompletableFuture<JSONObject>,
        val sequence: Long,
    )
    private val pending = ConcurrentHashMap<String, Pending>()
    private val pickerSurfaces = ConcurrentHashMap.newKeySet<String>()
    private val sequence = AtomicLong()
    @Volatile private var applicationContext: Context? = null
    @Volatile private var externalResponderLeaseUntilMs: Long = 0L

    fun question(context: Context, body: JSONObject): Pair<String, CompletableFuture<JSONObject>> = launch(context, "question", body)
    fun confirmation(context: Context, body: JSONObject): Pair<String, CompletableFuture<JSONObject>> = launch(context, "confirmation", body)
    fun picker(context: Context, body: JSONObject): Pair<String, CompletableFuture<JSONObject>> = launch(context, "picker", body)

    /**
     * Attach a user-side responder for a short renewable lease.
     *
     * The debug-only research provider owns the lease.  While it is live the
     * exact same pending request/future is used, but Android does not also
     * open a duplicate Activity.  Production builds have no caller for this
     * method and therefore always retain the normal trusted UI.
     */
    fun attachExternalResponder(leaseMs: Long) {
        require(leaseMs in 1_000L..120_000L) { "external responder lease is invalid" }
        externalResponderLeaseUntilMs = SystemClock.elapsedRealtime() + leaseMs
    }

    fun detachExternalResponder() {
        externalResponderLeaseUntilMs = 0L
    }

    fun externalResponderAttached(): Boolean =
        SystemClock.elapsedRealtime() < externalResponderLeaseUntilMs

    // A timed-out request may still have its OS picker on screen. Keep that
    // surface user-controlled until the owning Activity actually closes.
    fun hasUserPickerSurface(): Boolean = pickerSurfaces.isNotEmpty() || pending.values.any { it.kind == "picker" }
    fun isPickerSurfaceOpen(id: String): Boolean = id in pickerSurfaces
    fun pickerSurfaceOpened(id: String) { pickerSurfaces.add(id) }
    fun pickerSurfaceClosed(id: String) { pickerSurfaces.remove(id) }

    fun request(id: String): Pair<String, JSONObject>? = pending[id]?.let { it.kind to it.body }

    /**
     * Return immutable copies of the real user-visible requests in FIFO order.
     *
     * This is used only by the shell-guarded debug research provider.  It does
     * not expose a model capability and deliberately contains no fallback that
     * guesses which request a reply belongs to.
     */
    fun pendingRequests(): List<PendingRequest> = pending.entries
        .map { (id, value) ->
            val body = JSONObject(value.body.toString())
            PendingRequest(
                id = id,
                kind = value.kind,
                body = body,
                bodyDigest = JsonSupport.sha256(JsonSupport.canonical(body)),
                sequence = value.sequence,
            )
        }
        .sortedBy(PendingRequest::sequence)

    /** Settle exactly the request and body that the user actor observed. */
    fun settleObserved(
        id: String,
        expectedKind: String,
        expectedBodyDigest: String,
        result: JSONObject,
    ): Boolean {
        val current = pending[id] ?: return false
        if (current.kind != expectedKind) return false
        val digest = JsonSupport.sha256(JsonSupport.canonical(current.body))
        if (digest != expectedBodyDigest) return false
        if (!pending.remove(id, current)) return false
        current.future.complete(JSONObject(result.toString()))
        cancelNotification(id)
        return true
    }

    /** Cancel exactly the request and body that the user actor observed. */
    fun cancelObserved(
        id: String,
        expectedKind: String,
        expectedBodyDigest: String,
        reason: String,
    ): Boolean {
        val current = pending[id] ?: return false
        if (current.kind != expectedKind) return false
        val digest = JsonSupport.sha256(JsonSupport.canonical(current.body))
        if (digest != expectedBodyDigest) return false
        if (!pending.remove(id, current)) return false
        current.future.complete(
            JSONObject().put("cancelled", true).put("reason", reason),
        )
        cancelNotification(id)
        return true
    }

    /**
     * A notification PendingIntent can outlive the question that created it.
     * If such a stale notification is tapped while a newer request is pending,
     * recover to the newest live request instead of dropping the user on the
     * Agent home screen with the runtime still blocked.
     */
    fun resolve(id: String): ResolvedRequest? {
        val exact = pending[id]
        if (exact != null) return ResolvedRequest(id, exact.kind, exact.body)
        val latest = pending.entries.maxByOrNull { it.value.sequence } ?: return null
        return ResolvedRequest(latest.key, latest.value.kind, latest.value.body)
    }

    fun settle(id: String, result: JSONObject) {
        pending.remove(id)?.future?.complete(result)
        cancelNotification(id)
    }

    fun cancel(id: String, reason: String = "cancelled") {
        pending.remove(id)?.future?.complete(JSONObject().put("cancelled", true).put("reason", reason))
        cancelNotification(id)
    }

    fun cancelAll(context: Context? = applicationContext, reason: String = "agent_state_cleared") {
        context?.applicationContext?.let { applicationContext = it }
        pending.keys.toList().forEach { cancel(it, reason) }
        val notifications = applicationContext?.getSystemService(NotificationManager::class.java) ?: return
        notifications.activeNotifications
            .filter { it.tag?.startsWith("ui_") == true || it.notification.channelId == CHANNEL }
            .forEach { notifications.cancel(it.tag, it.id) }
    }

    private fun launch(context: Context, kind: String, body: JSONObject): Pair<String, CompletableFuture<JSONObject>> {
        applicationContext = context.applicationContext
        val id = "ui_${UUID.randomUUID()}"
        val future = CompletableFuture<JSONObject>()
        pending[id] = Pending(kind, JSONObject(body.toString()), future, sequence.incrementAndGet())
        // File grants must originate from the real OS picker. A text-only
        // external question/confirmation responder cannot fabricate a URI grant.
        if (externalResponderAttached() && kind != "picker") return id to future
        val intent = Intent(context, TrustedActionActivity::class.java)
            .putExtra(TrustedActionActivity.EXTRA_REQUEST_ID, id)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (AgentActivity.foreground) {
            context.startActivity(intent)
        } else {
            val notifications = context.getSystemService(NotificationManager::class.java)
            if (!notifications.areNotificationsEnabled()) {
                pending.remove(id)
                future.complete(JSONObject().put("cancelled", true).put("reason", "notification_permission_required"))
                return id to future
            }
            notifications.createNotificationChannel(NotificationChannel(CHANNEL, "Agent questions", NotificationManager.IMPORTANCE_HIGH))
            val pendingIntent = PendingIntent.getActivity(context, id.hashCode(), intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            notifications.notify(id, 1, android.app.Notification.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(if (kind == "picker") "OS-native Agent needs a selection" else "OS-native Agent needs your input")
                .setContentText(body.optString("summary", body.optString("title", "Tap to continue")))
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .build())
        }
        return id to future
    }

    private fun cancelNotification(id: String) {
        applicationContext?.getSystemService(NotificationManager::class.java)?.cancel(id, 1)
    }

    private const val CHANNEL = "osnative-questions"
}
