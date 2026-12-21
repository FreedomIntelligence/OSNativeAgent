package org.osnative.agent.runtime

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.app.AlarmManager
import android.location.Location
import android.location.LocationManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.CancellationSignal
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import org.osnative.agent.AgentApplication
import org.osnative.agent.core.JsonSupport
import org.osnative.agent.core.PrivacyRedactor
import org.osnative.agent.monitor.WorldObservationPolicy
import org.osnative.agent.ui.TaskConfirmationWaivers
import org.osnative.agent.ui.TrustedActionCoordinator
import org.osnative.agent.ui.ConfirmationPolicy
import java.io.BufferedReader
import java.io.BufferedOutputStream
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class RuntimeClientService : Service() {
    interface Listener { fun onRuntimeEvent(type: String, body: JSONObject) }

    private val graph by lazy { (applicationContext as AgentApplication).graph }
    private val executor = Executors.newCachedThreadPool()
    private val stateSender = Executors.newSingleThreadExecutor()
    private val retryExecutor = Executors.newSingleThreadScheduledExecutor()
    private val pendingRetries = PendingRetryQueue(
        schedule = { delay, callback ->
            val future = retryExecutor.schedule({ callback() }, delay, TimeUnit.MILLISECONDS)
            val cancel: () -> Unit = { future.cancel(false); Unit }
            cancel
        },
        replay = { messageId -> replayPendingMessage(messageId) },
    )
    private val listeners = CopyOnWriteArraySet<Listener>()
    private val running = AtomicBoolean(false)
    private val sendLock = Any()
    @Volatile private var socket: Socket? = null
    @Volatile private var writer: BufferedOutputStream? = null
    @Volatile private var connectionId = ""
    @Volatile private var outgoingSequence = 0L
    @Volatile private var incomingSequence = 0L
    @Volatile private var authenticated = false
    @Volatile private var lastMonitorLocation: Location? = null
    private val locationRequestPending = AtomicBoolean(false)
    private val stateLock = Any()
    private val stateInstanceId = "state_${UUID.randomUUID()}"
    private var stateRevision = 0L
    private var clockEpoch = 0L
    private var lastState: JSONObject? = null
    private var lastStateWallMs = 0L
    private var lastStateElapsedMs = 0L
    private var locationEpochStartedElapsedNanos = 0L
    @Volatile var status: String = "stopped"
        private set

    private val systemReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_BATTERY_LOW -> {
                    graph.monitors.onEvent("battery", "low", "android", batteryPayload(intent), "Battery entered low state.")
                    publishStateChange("battery_low", setOf("battery"))
                }
                Intent.ACTION_BATTERY_OKAY -> {
                    graph.monitors.onEvent("battery", "okay", "android", batteryPayload(intent), "Battery left low state.")
                    publishStateChange("battery_okay", setOf("battery"))
                }
                Intent.ACTION_POWER_CONNECTED, Intent.ACTION_POWER_DISCONNECTED -> {
                    graph.monitors.onEvent("battery", "charging_changed", "android", batteryPayload(intent), "Charging state changed.")
                    publishStateChange("charging_changed", setOf("battery"))
                }
                Intent.ACTION_BATTERY_CHANGED -> {
                    graph.monitors.onEvent("battery", "threshold_crossed", "android", batteryPayload(intent), "Battery percentage changed across a registered threshold.")
                    publishStateChange("battery_changed", setOf("battery"))
                }
                PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> {
                    graph.monitors.onEvent("power", "power_save_changed", "android", JSONObject(), "Power-save mode changed.")
                    publishStateChange("power_save_changed", setOf("power"))
                }
                AudioManager.RINGER_MODE_CHANGED_ACTION -> publishStateChange("ringer_mode_changed", setOf("sound"))
                NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED -> publishStateChange("do_not_disturb_changed", setOf("sound"))
                Intent.ACTION_HEADSET_PLUG -> publishStateChange("headset_changed", setOf("sound"))
                Intent.ACTION_AIRPLANE_MODE_CHANGED -> publishStateChange("airplane_mode_changed", setOf("network"))
                AlarmManager.ACTION_NEXT_ALARM_CLOCK_CHANGED -> publishStateChange("next_alarm_changed", setOf("next_alarm"))
                Intent.ACTION_SCREEN_ON -> {
                    graph.monitors.onEvent("screen", "interactive", "android", JSONObject().put("state", "interactive"), "The screen became interactive.")
                    publishStateChange("screen_on", setOf("screen"))
                }
                Intent.ACTION_SCREEN_OFF -> {
                    graph.monitors.onEvent("screen", "locked", "android", JSONObject().put("state", "screen_off"), "The screen turned off or locked.")
                    publishStateChange("screen_off", setOf("screen"))
                }
                Intent.ACTION_USER_PRESENT -> {
                    graph.monitors.onEvent("screen", "unlocked_by_user", "android", JSONObject().put("state", "user_present"), "The user unlocked the device.")
                    publishStateChange("user_present", setOf("screen"))
                }
                Intent.ACTION_TIME_CHANGED -> {
                    publishStateChange("time_changed", setOf("time_locale"), true)
                    graph.monitors.reconcileDeadlines()
                }
                Intent.ACTION_TIMEZONE_CHANGED -> {
                    publishStateChange("timezone_changed", setOf("time_locale"), true)
                    graph.monitors.reconcileDeadlines()
                }
                Intent.ACTION_DATE_CHANGED -> publishStateChange("date_changed", setOf("time_locale"))
                Intent.ACTION_LOCALE_CHANGED -> publishStateChange("locale_changed", setOf("time_locale"))
            }
        }
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = networkEvent("available", network)
        override fun onLost(network: Network) = networkEvent("lost", network)
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = networkEvent("capabilities_changed", network, capabilities)
    }

    // Bluetooth headsets have no broadcast an unprivileged receiver can rely on.
    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) = publishStateChange("audio_device_added", setOf("sound"))
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) = publishStateChange("audio_device_removed", setOf("sound"))
    }
    // API 29+. Held as Any so API 28 never loads the listener interface.
    private var thermalListener: Any? = null
    @Volatile private var lastAmbientLocation: Location? = null
    @Volatile private var lastAmbientSampleElapsedMs = 0L

    override fun onCreate() {
        super.onCreate()
        instance = this
        graph.system.ambientLocation = null
        clockEpoch = getSharedPreferences("osnative-clock-state", MODE_PRIVATE).getLong("clock_epoch", 0L)
        createChannels()
        startForeground(NOTIFICATION_ID, runtimeNotification("Starting"))
        graph.monitors.eventSink = { id, body -> sendQueued(id, "session.event", body) }
        // Best effort: a missed live frame is recovered by the reconnect replay.
        // Listener callbacks run on the main thread, so never write the socket here.
        graph.monitors.observationSink = { sequence, entry ->
            if (authenticated) executor.execute { sendIfConnected("world.observation", JSONObject(entry.toString()).put("journal_seq", sequence)) }
        }
        graph.broker.auditSink = { row -> sendIfConnected("audit.entry", row) }
        registerSystemSources()
        // Re-arm future alarms and persist any overdue event before connecting.
        // This is idempotent across ordinary service restarts and device boot.
        graph.monitors.reconcileDeadlines()
        running.set(true)
        executor.execute(::connectionLoop)
        executor.execute(::locationMonitorLoop)
    }

    override fun onDestroy() {
        running.set(false)
        pendingRetries.close()
        retryExecutor.shutdownNow()
        closeConnection()
        runCatching { unregisterReceiver(systemReceiver) }
        runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(networkCallback) }
        runCatching { getSystemService(AudioManager::class.java).unregisterAudioDeviceCallback(audioDeviceCallback) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            (thermalListener as? PowerManager.OnThermalStatusChangedListener)?.let { listener ->
                runCatching { getSystemService(PowerManager::class.java).removeThermalStatusListener(listener) }
            }
        }
        stateSender.shutdownNow()
        executor.shutdownNow()
        if (instance === this) instance = null
        status = "stopped"
        notifyListeners("runtime.status", JSONObject().put("status", status).put("endpoint", graph.secure.endpoint))
        // Do not replace the foreground notification with an ongoing
        // "stopped" row.  Component-level isolation for controller-only GUI
        // evaluation must be able to stop the model/runtime link while keeping
        // the package's Accessibility instrumentation bound.
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        runCatching { getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID) }
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY
    override fun onBind(intent: Intent?): IBinder? = null

    fun addListener(listener: Listener) { listeners += listener }
    fun removeListener(listener: Listener) { listeners -= listener }

    fun pair(code: String, endpoint: String, callback: (Result<Unit>) -> Unit) {
        executor.execute {
            callback(runCatching {
                require(code.matches(Regex("\\d{8}"))) { "pairing code must contain eight digits" }
                graph.secure.endpoint = endpoint
                val (host, port) = parseEndpoint(endpoint)
                Socket().use { pairSocket ->
                    pairSocket.connect(InetSocketAddress(host, port), 8_000)
                    pairSocket.soTimeout = 10_000
                    val messageId = "pair_${UUID.randomUUID()}"
                    val request = JSONObject().put("protocol", "osa-pair/1").put("type", "pair.request")
                        .put("message_id", messageId).put("code", code).put("device_id", graph.secure.deviceId())
                    val output = pairSocket.getOutputStream().bufferedWriter()
                    output.write(request.toString())
                    output.newLine()
                    output.flush()
                    val response = pairSocket.getInputStream().bufferedReader().readLine()?.let(::JSONObject)
                        ?: throw IllegalStateException("runtime closed pairing connection")
                    require(response.optString("type") == "pair.accepted" && response.optString("request_message_id") == messageId) {
                        "runtime rejected the pairing code"
                    }
                    graph.secure.saveCredential(response.getString("credential"))
                }
                closeConnection()
                updateStatus("paired; reconnecting")
            })
        }
    }

    fun unpair() {
        graph.secure.clearCredential()
        closeConnection()
        updateStatus("not paired")
    }

    fun submitQuery(text: String, sessionId: String? = null): String {
        require(graph.secure.agentEnabled) { "Agent activation is disabled" }
        val queryId = "q_${UUID.randomUUID()}"
        enqueueQuery(queryId, sessionId, text)
        return queryId
    }

    private fun enqueueQuery(queryId: String, targetSession: String?, text: String) {
        val messageId = "msg_${UUID.randomUUID()}"
        val safe = text.trim().take(16 * 1024)
        require(safe.isNotEmpty()) { "query is empty" }
        if (targetSession != null) graph.store.upsertSession(targetSession, safe.take(120))
        val submittedAt = java.time.Instant.now().toString()
        val body = JSONObject().put("query_id", queryId)
            .put("text", safe).put("created_at", submittedAt)
            .put("created_at_device", submittedAt)
            .put("timezone_at_submission", java.time.ZoneId.systemDefault().id)
        if (targetSession != null) body.put("session_id", targetSession)
        enqueueAndSend(messageId, "query", body, targetSession, 24 * 60 * 60_000L)
    }

    fun clearRuntimeSessions() {
        sendIfConnected("runtime.clear", JSONObject())
    }

    fun refreshCapabilities() {
        graph.appFunctions.refresh()
        sendSnapshot()
    }

    fun publishCapabilities() {
        sendSnapshot()
    }

    fun emergencyStop() {
        graph.broker.setEmergencyStopped(true)
        closeConnection()
        updateStatus("emergency stop")
    }

    private fun connectionLoop() {
        var backoff = 1_000L
        while (running.get()) {
            val credential = graph.secure.credential()
            if (credential == null) {
                updateStatus("not paired")
                sleep(1_000)
                continue
            }
            try {
                connectAndRead(credential)
                backoff = 1_000
            } catch (error: Exception) {
                Log.w(TAG, "runtime link closed: ${error.message}")
                updateStatus("offline; retrying")
                closeConnection()
                sleep(backoff)
                backoff = (backoff * 2).coerceAtMost(30_000)
            }
        }
    }

    private fun connectAndRead(credential: String) {
        val (host, port) = parseEndpoint(graph.secure.endpoint)
        val current = Socket()
        current.keepAlive = true
        current.tcpNoDelay = true
        current.connect(InetSocketAddress(host, port), 8_000)
        current.soTimeout = 0
        socket = current
        writer = BufferedOutputStream(current.getOutputStream())
        connectionId = "conn_${UUID.randomUUID()}"
        outgoingSequence = 0
        incomingSequence = 0
        authenticated = false
        updateStatus("authenticating")
        sendFrame("hello", JSONObject()
            .put("device_id", graph.secure.deviceId())
            .put("package", packageName)
            .put("api_level", Build.VERSION.SDK_INT)
            .put("active_session_id", graph.store.latestSessionId() ?: JSONObject.NULL)
            .put("session_cursors", graph.store.sessionCursors())
            .put("session_refs", graph.store.sessionReferences()))
        BufferedReader(InputStreamReader(current.getInputStream(), Charsets.UTF_8)).use { input ->
            while (running.get() && !current.isClosed) {
                val line = input.readLine() ?: break
                val frame = WireProtocol.decode(line, credential, connectionId, incomingSequence)
                incomingSequence = frame.sequence
                handle(frame)
            }
        }
        throw IllegalStateException("runtime connection ended")
    }

    private fun handle(frame: WireFrame) {
        when (frame.type) {
            "hello.accept" -> {
                authenticated = true
                ConfirmationPolicy.apply(frame.body.optString("confirmation_policy").takeIf(String::isNotBlank))
                updateStatus("connected")
                graph.appFunctions.refresh()
                sendSnapshot()
                sendStateSnapshot()
                sendObservationReplay()
                replayPending()
            }
            "system.state.resync" -> sendStateSnapshot(frame.messageId)
            "system.state.refresh" -> publishStateChange(
                "agent_step", emptySet(), requestMessageId = frame.messageId, refreshAll = true,
            )
            "tools.refresh" -> sendSnapshot()
            "tools.snapshot.ack" -> notifyListeners(frame.type, frame.body)
            "query.accepted" -> {
                frame.body.optString("request_message_id").takeIf(String::isNotBlank)?.let(::acknowledgePending)
                val sessionId = frame.body.getString("session_id")
                graph.store.upsertSession(sessionId)
                notifyListeners(frame.type, frame.body)
            }
            "query.rejected" -> {
                if (PendingAckPolicy.queryRejected(frame.body.optBoolean("retryable", false)) ==
                    PendingAckAction.ACKNOWLEDGE) {
                    frame.body.optString("request_message_id").takeIf(String::isNotBlank)
                        ?.let(::acknowledgePending)
                } else {
                    // A model/router failure is not a broken TCP connection.
                    frame.body.optString("request_message_id").takeIf(String::isNotBlank)
                        ?.let(pendingRetries::retry)
                }
                notifyListeners(frame.type, frame.body)
            }
            "session.event.ack" -> {
                val action = PendingAckPolicy.sessionEvent(
                    accepted = frame.body.optBoolean("accepted", false),
                    retryable = frame.body.optBoolean("retryable", false),
                )
                if (action == PendingAckAction.ACKNOWLEDGE) {
                    frame.body.optString("request_message_id").takeIf(String::isNotBlank)
                        ?.let(::acknowledgePending)
                } else {
                    frame.body.optString("request_message_id").takeIf(String::isNotBlank)
                        ?.let(pendingRetries::retry)
                }
                notifyListeners(frame.type, frame.body)
            }
            "tool.call" -> executor.execute { handleTool(frame) }
            "ask_user" -> executor.execute { handleQuestion(frame) }
            "task.authorize" -> executor.execute { handleTaskAuthorization(frame) }
            "task.revoke" -> {
                TaskConfirmationWaivers.revokeTask(frame.body.optString("session_id"), frame.body.optString("task_id"))
                sendIfConnected("task.revoked", JSONObject().put("request_message_id", frame.messageId))
            }
            "client.query" -> executor.execute { handleClientQuery(frame) }
            "client.control" -> executor.execute { handleClientControl(frame) }
            "ping" -> sendIfConnected("pong", JSONObject().put("request_message_id", frame.messageId))
            "session.created", "agent.tool.started", "agent.tool.finished", "agent.message", "agent.idle", "agent.error" -> {
                val sessionId = frame.body.optString("session_id")
                val eventSeq = frame.body.optLong("event_seq", -1)
                if (sessionId.isNotBlank() && eventSeq >= 0) graph.store.updateSessionCursor(sessionId, eventSeq)
                notifyListeners(frame.type, frame.body)
            }
            else -> Log.w(TAG, "ignored runtime frame ${frame.type}")
        }
    }

    private fun handleClientQuery(frame: WireFrame) {
        val queryId = frame.body.optString("query_id")
        val sessionId = frame.body.optString("session_id")
        val text = frame.body.optString("text")
        val error = when {
            !graph.secure.agentEnabled -> "AGENT_DISABLED"
            !queryId.matches(Regex("q_[A-Za-z0-9-]{8,120}")) -> "INVALID_QUERY_ID"
            !sessionId.matches(Regex("osa_[A-Za-z0-9-]{8,120}")) -> "INVALID_SESSION_ID"
            text.isBlank() || text.length > 16 * 1024 -> "INVALID_QUERY"
            else -> null
        }
        if (error == null) enqueueQuery(queryId, sessionId, text)
        sendIfConnected("client.query.result", JSONObject()
            .put("request_message_id", frame.messageId)
            .put("accepted", error == null)
            .put("query_id", queryId)
            .put("session_id", sessionId)
            .put("code", error ?: JSONObject.NULL))
    }

    private fun handleClientControl(frame: WireFrame) {
        val operation = frame.body.optString("operation")
        val error = when (operation) {
            "enable" -> { graph.setAgentEnabled(true); null }
            "disable" -> { graph.setAgentEnabled(false); null }
            "clear" -> { graph.clearRunState(); null }
            "status" -> null
            else -> "UNKNOWN_OPERATION"
        }
        sendIfConnected("client.control.result", JSONObject()
            .put("request_message_id", frame.messageId)
            .put("ok", error == null)
            .put("operation", operation)
            .put("device_identity", deviceIdentity())
            .put("agent_enabled", graph.secure.agentEnabled)
            .put("accessibility_connected", org.osnative.agent.gui.AgentAccessibilityService.instance != null)
            .put("session_count", graph.store.sessions().length())
            .put("monitor_count", graph.store.monitors().size)
            .put("pending_delivery_count", graph.store.pendingDeliveryCount())
            .put("code", error ?: JSONObject.NULL))
        notifyListeners("agent.activation", JSONObject().put("enabled", graph.secure.agentEnabled))
    }

    /** Private control-plane identity, shared by the live link and shell preflight. */
    fun deviceIdentity(): JSONObject = JSONObject()
        .put("device_id", graph.secure.deviceId())
        .put("state_instance_id", stateInstanceId)

    private fun handleTool(frame: WireFrame) {
        val body = frame.body
        val result = graph.broker.execute(org.osnative.agent.broker.BrokerRequest(
            sessionId = body.getString("session_id"), callId = body.getString("call_id"),
            capabilityId = body.getString("capability_id"), arguments = body.optJSONObject("arguments") ?: JSONObject(),
        ))
        sendIfConnected("tool.result", JSONObject()
            .put("request_message_id", frame.messageId)
            .put("session_id", body.getString("session_id"))
            .put("call_id", body.getString("call_id"))
            .put("result", result.toJson()))
    }

    private fun handleQuestion(frame: WireFrame) {
        val (_, future) = TrustedActionCoordinator.question(this, frame.body)
        val result = runCatching { future.get(30, TimeUnit.MINUTES) }.getOrElse { JSONObject().put("cancelled", true).put("reason", "timeout") }
        if (result.optBoolean("cancelled")) {
            sendIfConnected("user.cancelled", JSONObject()
                .put("request_message_id", frame.messageId).put("question_id", frame.body.getString("question_id"))
                .put("payload_digest", frame.body.getString("payload_digest")))
        } else {
            sendIfConnected("user.answer", JSONObject()
                .put("request_message_id", frame.messageId).put("question_id", frame.body.getString("question_id"))
                .put("payload_digest", frame.body.getString("payload_digest")).put("answers", result.getJSONArray("answers")))
        }
    }

    /**
     * One trusted decision for a delegated task. The user sees the task, the
     * delegation and the operations on this device's own screen; only an
     * approval observed here waives later per-message confirmations.
     */
    private fun handleTaskAuthorization(frame: WireFrame) {
        val body = frame.body
        val sessionId = body.optString("session_id")
        val taskId = body.optString("task_id")
        val operations = body.optJSONArray("operations") ?: JSONArray()
        val recipients = body.optJSONArray("message_recipients")
            ?.let { list -> (0 until list.length()).map { list.getString(it).trim() }.filter(String::isNotEmpty) }
            .orEmpty()
        val message = buildString {
            append("Task: ").append(body.optString("task_title").take(200))
            append("\nYour instruction: ").append(body.optString("reason").take(300))
            append("\n\nAllow for this task, without asking again each time:")
            for (index in 0 until operations.length()) append("\n- ").append(operations.getString(index).take(160))
            if (recipients.isNotEmpty()) append("\nMessages only to: ").append(recipients.joinToString(", ").take(300))
            append("\n\nPayments still ask you each time. Ends when the task closes.")
        }
        val approved = graph.secure.agentEnabled && sessionId.isNotBlank() && taskId.isNotBlank() && runCatching {
            val (_, future) = TrustedActionCoordinator.confirmation(this, JSONObject()
                .put("title", "Allow for this task?").put("message", message))
            future.get(9, TimeUnit.MINUTES).optBoolean("approved")
        }.getOrDefault(false)
        if (approved && recipients.isNotEmpty()) {
            val expiresAt = body.optLong("expires_at_ms", System.currentTimeMillis() + TimeUnit.DAYS.toMillis(7))
            TaskConfirmationWaivers.grant(sessionId, taskId, "send_message", recipients, expiresAt)
        }
        sendIfConnected("task.authorization", JSONObject()
            .put("request_message_id", frame.messageId)
            .put("approved", approved)
            .put("waived_recipients", JSONArray(if (approved) recipients else emptyList<String>())))
    }

    private fun sendSnapshot() {
        if (authenticated) sendIfConnected("tools.snapshot", graph.broker.snapshot())
    }

    /** Journal entries are context, not deliveries: replay recent ones and let runtime de-duplicate. */
    private fun sendObservationReplay() {
        val entries = org.json.JSONArray()
        for ((sequence, entry) in graph.monitors.recentObservations()) {
            entries.put(JSONObject(entry.toString()).put("journal_seq", sequence))
        }
        if (entries.length() > 0) sendIfConnected("world.observation.replay", JSONObject().put("observations", entries))
    }

    private fun replayPending() {
        for ((messageId, type, body) in graph.store.pending()) {
            runCatching { sendFrame(type, body, messageId) }.onFailure { return }
        }
    }

    private fun acknowledgePending(messageId: String) {
        graph.store.acknowledgePending(messageId)
        pendingRetries.acknowledge(messageId)
    }

    private fun replayPendingMessage(messageId: String) {
        if (!running.get()) return
        val pending = graph.store.pending().firstOrNull { it.first == messageId }
        if (pending == null) {
            pendingRetries.acknowledge(messageId)
            return
        }
        // Actual socket failures still use the existing reconnect/replay loop.
        if (authenticated) sendQueued(pending.first, pending.second, pending.third)
    }

    private fun enqueueAndSend(messageId: String, type: String, body: JSONObject, sessionId: String?, ttlMs: Long) {
        graph.store.enqueue(messageId, type, sessionId, body, ttlMs)
        // Queries and monitor events can originate on Android's main thread
        // (Activity callbacks and BroadcastReceivers). Socket I/O there raises
        // NetworkOnMainThreadException, so queued delivery always leaves the
        // caller immediately and is retried by replayPending after reconnect.
        sendQueued(messageId, type, body)
    }

    private fun sendQueued(messageId: String, type: String, body: JSONObject) {
        if (authenticated) executor.execute {
            runCatching { sendFrame(type, body, messageId) }
                .onFailure {
                    Log.w(TAG, "queued $type delivery failed: ${it.message}")
                    closeConnection()
                }
        }
    }

    private fun sendIfConnected(type: String, body: JSONObject): Boolean =
        if (!authenticated) false else runCatching { sendFrame(type, body); true }
            .onFailure { Log.w(TAG, "$type delivery failed: ${it.javaClass.simpleName}: ${it.message}") }
            .getOrDefault(false)

    private fun sendFrame(type: String, body: JSONObject, messageId: String = "msg_${UUID.randomUUID()}") {
        val credential = graph.secure.credential() ?: throw IllegalStateException("not paired")
        synchronized(sendLock) {
            val output = writer ?: throw IllegalStateException("runtime socket is offline")
            val line = WireProtocol.encode(credential, connectionId, ++outgoingSequence, type, body, messageId)
            // Write the delimiter in the same byte-array operation as the
            // frame. This keeps large capability snapshots atomic at the
            // application framing layer and avoids BufferedWriter chunk
            // interleaving at its 8 KiB character-buffer boundary.
            output.write("$line\n".toByteArray(Charsets.UTF_8))
            output.flush()
        }
    }

    private fun registerSystemSources() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_BATTERY_CHANGED); addAction(Intent.ACTION_BATTERY_LOW); addAction(Intent.ACTION_BATTERY_OKAY)
            addAction(Intent.ACTION_POWER_CONNECTED); addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED); addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_TIME_CHANGED); addAction(Intent.ACTION_TIMEZONE_CHANGED)
            addAction(Intent.ACTION_DATE_CHANGED); addAction(Intent.ACTION_LOCALE_CHANGED)
            addAction(AudioManager.RINGER_MODE_CHANGED_ACTION); addAction(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED)
            addAction(Intent.ACTION_HEADSET_PLUG); addAction(Intent.ACTION_AIRPLANE_MODE_CHANGED)
            addAction(AlarmManager.ACTION_NEXT_ALARM_CLOCK_CHANGED)
        }
        registerReceiver(systemReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        runCatching { getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(networkCallback) }
        runCatching { getSystemService(AudioManager::class.java).registerAudioDeviceCallback(audioDeviceCallback, null) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val listener = PowerManager.OnThermalStatusChangedListener { publishStateChange("thermal_status_changed", setOf("power")) }
            thermalListener = listener
            runCatching { getSystemService(PowerManager::class.java).addThermalStatusListener(mainExecutor, listener) }
        }
    }

    private fun locationMonitorLoop() {
        while (running.get()) {
            if (checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
                // Monitors keep their 30 s cadence; ambient state is coarser context.
                val ambientDue = SystemClock.elapsedRealtime() - lastAmbientSampleElapsedMs >=
                    WorldObservationPolicy.AMBIENT_LOCATION_INTERVAL_MS
                if (graph.monitors.hasSource("location") || ambientDue) sampleLocationForMonitors()
            } else if (graph.system.ambientLocation != null) {
                graph.system.ambientLocation = null
                lastAmbientLocation = null
                publishStateChange("location_unavailable", setOf("location"))
            }
            sleep(30_000)
        }
    }

    @Suppress("MissingPermission")
    private fun sampleLocationForMonitors() {
        if (!locationRequestPending.compareAndSet(false, true)) return
        val manager = getSystemService(LocationManager::class.java)
        if (manager == null) {
            locationRequestPending.set(false)
            return
        }
        val fine = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val provider = when {
            fine && manager.isProviderEnabled(LocationManager.GPS_PROVIDER) -> LocationManager.GPS_PROVIDER
            manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER) -> LocationManager.NETWORK_PROVIDER
            else -> manager.allProviders.firstOrNull()
        }
        if (provider == null) {
            locationRequestPending.set(false)
            return
        }
        val cancellation = CancellationSignal()
        runCatching {
            manager.getCurrentLocation(provider, cancellation, mainExecutor) { value ->
                locationRequestPending.set(false)
                value?.let(::publishLocation)
            }
        }.onFailure {
            locationRequestPending.set(false)
            runCatching { manager.getLastKnownLocation(provider) }.getOrNull()?.let(::publishLocation)
        }
    }

    private fun publishLocation(value: Location) {
        synchronized(stateLock) {
            if (StateClockPolicy.hasDiscontinuity(
                    lastStateWallMs, lastStateElapsedMs, System.currentTimeMillis(), SystemClock.elapsedRealtime(),
                )) {
                publishStateChange("time_changed", setOf("time_locale"), true)
            }
            if (!StateClockPolicy.acceptsLocation(
                    value.time, value.elapsedRealtimeNanos, locationEpochStartedElapsedNanos,
                    System.currentTimeMillis(), SystemClock.elapsedRealtimeNanos(),
                )) return
            publishAmbientLocation(value)
            publishMonitorLocation(value)
        }
    }

    private fun publishAmbientLocation(value: Location) {
        lastAmbientSampleElapsedMs = SystemClock.elapsedRealtime()
        val previous = lastAmbientLocation
        if (!WorldObservationPolicy.publishesLocation(previous?.distanceTo(value), value.accuracy)) return
        lastAmbientLocation = Location(value)
        graph.system.ambientLocation = JSONObject()
            .put("latitude", value.latitude)
            .put("longitude", value.longitude)
            .put("accuracy_m", value.accuracy)
            .put("provider", value.provider ?: JSONObject.NULL)
            .put("sampled_at", java.time.Instant.ofEpochMilli(value.time).toString())
        publishStateChange("location_changed", setOf("location"))
    }

    private fun publishMonitorLocation(value: Location) {
        val previous = lastMonitorLocation
        if (previous != null && previous.distanceTo(value) < maxOf(25f, value.accuracy.coerceAtMost(250f))) return
        lastMonitorLocation = Location(value)
        val payload = JSONObject()
            .put("latitude", value.latitude)
            .put("longitude", value.longitude)
            .put("accuracy_m", value.accuracy)
            .put("sample_time", java.time.Instant.ofEpochMilli(value.time).toString())
        graph.monitors.onEvent("location", "changed", "android", payload, "Device location changed across a registered boundary.")
    }

    /** Discard old-epoch fixes without changing their original sampling timestamps. */
    private fun invalidateLocationForClockChange() {
        locationEpochStartedElapsedNanos = SystemClock.elapsedRealtimeNanos()
        graph.system.ambientLocation = null
        lastAmbientLocation = null
        lastMonitorLocation = null
        lastAmbientSampleElapsedMs = 0L
    }

    private fun networkEvent(type: String, network: Network, supplied: NetworkCapabilities? = null) {
        val manager = getSystemService(ConnectivityManager::class.java)
        val capabilities = supplied ?: manager.getNetworkCapabilities(network)
        val payload = JSONObject()
            .put("validated", capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true)
            .put("transport", when {
                capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> "wifi"
                capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> "cellular"
                capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true -> "ethernet"
                else -> "other"
            })
        graph.monitors.onEvent("network", type, "android", payload, "Network state changed: $type.")
        publishStateChange("network_$type", setOf("network"))
    }

    fun publishStateChange(
        reason: String,
        fields: Set<String>,
        clockDiscontinuity: Boolean = false,
        overrides: JSONObject = JSONObject(),
        requestMessageId: String? = null,
        refreshAll: Boolean = false,
    ) {
        if (fields.isEmpty() && !refreshAll) return
        synchronized(stateLock) {
            val priorWall = lastStateWallMs
            val priorElapsed = lastStateElapsedMs
            val changedClock = clockDiscontinuity || StateClockPolicy.hasDiscontinuity(
                priorWall, priorElapsed, System.currentTimeMillis(), SystemClock.elapsedRealtime(),
            )
            if (changedClock) invalidateLocationForClockChange()
            var sample = captureStableState()
            var current = sample.state
            var nowWall = sample.wallMs
            var nowElapsed = sample.elapsedMs
            // A clock reset can race a context read before its Android broadcast.
            val discontinuity = changedClock || StateClockPolicy.hasDiscontinuity(
                priorWall, priorElapsed, nowWall, nowElapsed,
            )
            if (discontinuity && !changedClock) {
                invalidateLocationForClockChange()
                sample = captureStableState()
                current = sample.state
                nowWall = sample.wallMs
                nowElapsed = sample.elapsedMs
            }
            val changed = JSONObject()
            val previous = lastState
            val considered = if (refreshAll || discontinuity) current.keys().asSequence().toSet() else fields
            for (field in considered) {
                if (!current.has(field)) continue
                val next = if (overrides.has(field)) overrides.opt(field) else current.opt(field)
                if (discontinuity || !sameStableState(previous?.opt(field), next)) changed.put(field, next)
            }
            if (changed.length() == 0 && requestMessageId == null && !discontinuity) return
            // Every published state head has one current device-time observation.
            changed.put("observed_at", current.get("observed_at"))
            changed.put("time_locale", current.get("time_locale"))
            if (discontinuity) {
                clockEpoch += 1L
                getSharedPreferences("osnative-clock-state", MODE_PRIVATE).edit()
                    .putLong("clock_epoch", clockEpoch).apply()
            }
            stateRevision += 1L
            val merged = if (discontinuity) JSONObject() else JSONObject(previous?.toString() ?: "{}")
            for (field in changed.keys()) merged.put(field, changed.opt(field))
            lastState = merged
            lastStateWallMs = nowWall
            lastStateElapsedMs = nowElapsed
            val body = stateEnvelope(nowWall, nowElapsed)
                .put("reason", reason.take(120))
                .put("changed", changed)
            if (discontinuity) {
                body.put("full_state", true)
                if (priorWall > 0L && priorElapsed > 0L) {
                    val expectedWall = priorWall + (nowElapsed - priorElapsed)
                    body.put("clock_discontinuity", JSONObject()
                        .put("previous_device_time", java.time.Instant.ofEpochMilli(expectedWall).toString())
                        .put("current_device_time", java.time.Instant.ofEpochMilli(nowWall).toString())
                        .put("jump_ms", nowWall - expectedWall)
                        .put("reason", reason.take(120)))
                }
            }
            requestMessageId?.let { body.put("request_message_id", it) }
            enqueueStateFrame("system.state.delta", body)
        }
    }

    private fun sendStateSnapshot(requestMessageId: String? = null) {
        synchronized(stateLock) {
            val priorWall = lastStateWallMs
            val priorElapsed = lastStateElapsedMs
            var discontinuity = StateClockPolicy.hasDiscontinuity(
                priorWall, priorElapsed, System.currentTimeMillis(), SystemClock.elapsedRealtime(),
            )
            if (discontinuity) invalidateLocationForClockChange()
            var sample = captureStableState()
            var current = sample.state
            var nowWall = sample.wallMs
            var nowElapsed = sample.elapsedMs
            if (!discontinuity && StateClockPolicy.hasDiscontinuity(priorWall, priorElapsed, nowWall, nowElapsed)) {
                discontinuity = true
                invalidateLocationForClockChange()
                sample = captureStableState()
                current = sample.state
                nowWall = sample.wallMs
                nowElapsed = sample.elapsedMs
            }
            if (discontinuity) {
                clockEpoch += 1L
                getSharedPreferences("osnative-clock-state", MODE_PRIVATE).edit()
                    .putLong("clock_epoch", clockEpoch).apply()
            }
            stateRevision += 1L
            lastState = JSONObject(current.toString())
            lastStateWallMs = nowWall
            lastStateElapsedMs = nowElapsed
            val body = stateEnvelope(nowWall, nowElapsed).put("state", current)
            requestMessageId?.let { body.put("request_message_id", it) }
            enqueueStateFrame("system.state.snapshot", body)
        }
    }

    private data class StateCapture(val state: JSONObject, val wallMs: Long, val elapsedMs: Long)

    /** Discard a context read if its component observations crossed a clock reset. */
    private fun captureStableState(): StateCapture {
        repeat(3) {
            val beforeWall = System.currentTimeMillis()
            val beforeElapsed = SystemClock.elapsedRealtime()
            val current = graph.system.contextSnapshot()
            val afterWall = System.currentTimeMillis()
            val afterElapsed = SystemClock.elapsedRealtime()
            if (!StateClockPolicy.hasDiscontinuity(beforeWall, beforeElapsed, afterWall, afterElapsed)) {
                return StateCapture(
                    current,
                    java.time.Instant.parse(current.getString("observed_at")).toEpochMilli(),
                    afterElapsed,
                )
            }
            invalidateLocationForClockChange()
        }
        throw IllegalStateException("device_clock_changed_during_state_capture")
    }

    /** Called under stateLock, so revision order and delivery order agree. */
    private fun enqueueStateFrame(type: String, body: JSONObject) {
        if (!authenticated) return
        val sourceConnection = connectionId
        stateSender.execute {
            if (!authenticated || connectionId != sourceConnection) return@execute
            runCatching { sendFrame(type, body) }
                .onFailure {
                    Log.w(TAG, type + " delivery failed: " + it.message)
                    closeConnection()
                }
        }
    }

    private fun stateEnvelope(nowWall: Long, nowElapsed: Long): JSONObject = JSONObject()
        .put("state_instance_id", stateInstanceId)
        .put("revision", stateRevision)
        .put("clock_epoch", clockEpoch)
        .put("observed_at", java.time.Instant.ofEpochMilli(nowWall).toString())
        .put("device_elapsed_realtime_ms", nowElapsed)

    private fun sameStableState(first: Any?, second: Any?): Boolean =
        JsonSupport.canonical(withoutSampleTimes(first)) == JsonSupport.canonical(withoutSampleTimes(second))

    private fun withoutSampleTimes(value: Any?): Any? = when (value) {
        is JSONObject -> JSONObject().apply {
            for (key in value.keys()) if (key !in setOf("observed_at", "sampled_at", "time")) {
                put(key, withoutSampleTimes(value.opt(key)))
            }
        }
        is org.json.JSONArray -> org.json.JSONArray().apply {
            for (index in 0 until value.length()) put(withoutSampleTimes(value.opt(index)))
        }
        else -> value
    }

    private fun batteryPayload(intent: Intent): JSONObject {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        return JSONObject().put("percent", if (level < 0) -1 else level * 100 / scale)
            .put("charging", status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL)
    }

    private fun createChannels() {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_RUNTIME, "Agent runtime connection", NotificationManager.IMPORTANCE_LOW),
        )
    }

    private fun runtimeNotification(detail: String): Notification = Notification.Builder(this, CHANNEL_RUNTIME)
        .setSmallIcon(android.R.drawable.stat_notify_sync).setContentTitle("OS-native Agent")
        .setContentText("Runtime: $detail").setOngoing(true).build()

    private fun updateStatus(value: String) {
        status = value
        runCatching { getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, runtimeNotification(value)) }
        notifyListeners("runtime.status", JSONObject().put("status", value).put("endpoint", graph.secure.endpoint))
    }

    private fun notifyListeners(type: String, body: JSONObject) = listeners.forEach { listener ->
        runCatching { listener.onRuntimeEvent(type, JSONObject(body.toString())) }
    }

    private fun closeConnection() {
        authenticated = false
        synchronized(sendLock) {
            runCatching { writer?.close() }; writer = null
            runCatching { socket?.close() }; socket = null
        }
    }

    private fun parseEndpoint(value: String): Pair<String, Int> {
        val index = value.lastIndexOf(':')
        require(index > 0) { "endpoint must be host:port" }
        val host = value.substring(0, index).removePrefix("[").removeSuffix("]")
        val port = value.substring(index + 1).toInt()
        require(port in 1..65535) { "endpoint port is invalid" }
        return host to port
    }

    private fun sleep(milliseconds: Long) { try { Thread.sleep(milliseconds.coerceAtMost(30_000)) } catch (_: InterruptedException) { Thread.currentThread().interrupt() } }

    companion object {
        @Volatile var instance: RuntimeClientService? = null
            private set
        private const val TAG = "OsNativeRuntime"
        private const val CHANNEL_RUNTIME = "osnative-runtime"
        private const val NOTIFICATION_ID = 37001

        fun start(context: Context) {
            context.startForegroundService(Intent(context, RuntimeClientService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, RuntimeClientService::class.java))
        }
    }
}
