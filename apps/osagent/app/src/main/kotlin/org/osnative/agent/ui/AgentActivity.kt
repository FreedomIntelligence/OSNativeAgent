package org.osnative.agent.ui

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.role.RoleManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import org.json.JSONObject
import org.osnative.agent.AgentApplication
import org.osnative.agent.runtime.RuntimeClientService

class AgentActivity : Activity(), RuntimeClientService.Listener {
    private val graph by lazy { (applicationContext as AgentApplication).graph }
    private lateinit var status: TextView
    private lateinit var catalog: TextView
    private lateinit var endpoint: EditText
    private lateinit var pairingCode: EditText
    private lateinit var query: EditText
    private lateinit var continueLatest: CheckBox
    private lateinit var activation: Switch
    private lateinit var log: TextView
    private var latestSession: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
        consumeIngress(intent)
        RuntimeClientService.start(this)
        if (intent.getBooleanExtra("open_permissions", false)) showPermissionDashboard()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        consumeIngress(intent)
        if (intent?.getBooleanExtra("open_permissions", false) == true) showPermissionDashboard()
    }

    override fun onResume() {
        super.onResume()
        foreground = true
        attachRuntime()
        refreshState()
    }

    override fun onPause() {
        foreground = false
        RuntimeClientService.instance?.removeListener(this)
        super.onPause()
    }

    override fun onRuntimeEvent(type: String, body: JSONObject) {
        runOnUiThread {
            if (type == "runtime.status") status.text = "Runtime: ${body.optString("status")}\n${body.optString("endpoint")}" 
            if (type == "query.accepted") latestSession = body.optString("session_id").takeIf(String::isNotBlank)
            if (type == "agent.message") append("Agent: ${body.optString("text")}")
            else if (type.startsWith("agent.tool")) append("${if (type.endsWith("started")) "Using" else "Finished"}: ${body.optString("tool", body.optString("call_id"))}")
            else if (type == "agent.error" || type == "query.rejected") append("Error: ${body.optString("reason", body.optString("error"))}")
            refreshState()
        }
    }

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 44, 36, 56)
            setBackgroundColor(Color.rgb(246, 247, 251))
        }
        root.addView(TextView(this).apply { text = "OS-native Agent"; textSize = 28f; setTextColor(Color.rgb(25, 30, 45)) })
        root.addView(TextView(this).apply {
            text = "One Query → DeepSeekHarness Session → Android OS Broker"
            textSize = 14f; setPadding(0, 4, 0, 24)
        })
        status = TextView(this).apply { text = "Runtime: starting"; setPadding(0, 8, 0, 8) }
        catalog = TextView(this).apply { setPadding(0, 0, 0, 20) }
        root.addView(status); root.addView(catalog)

        activation = Switch(this).apply {
            text = "Agent enabled — allow user and monitored-event activation"
            isChecked = graph.secure.agentEnabled
            setOnCheckedChangeListener { _, enabled ->
                graph.setAgentEnabled(enabled)
                append(if (enabled) "Agent activation enabled." else "Agent activation disabled.")
            }
        }
        root.addView(activation)
        root.addView(button("Clear test state") { confirmClearRunState() })

        endpoint = EditText(this).apply { hint = "Runtime endpoint"; setText(graph.secure.endpoint); isSingleLine = true }
        pairingCode = EditText(this).apply { hint = "8-digit pairing code"; inputType = android.text.InputType.TYPE_CLASS_NUMBER; isSingleLine = true }
        root.addView(endpoint); root.addView(pairingCode)
        root.addView(horizontal(
            button("Pair") {
                RuntimeClientService.instance?.pair(pairingCode.text.toString(), endpoint.text.toString().trim()) { result ->
                    runOnUiThread { append(result.fold({ "Pairing accepted." }, { "Pairing failed: ${it.message}" })) }
                } ?: append("Runtime service is still starting.")
            },
            button("Disconnect") { RuntimeClientService.instance?.unpair(); append("Pairing credential removed from the Agent App.") },
        ))

        root.addView(TextView(this).apply { text = "Query"; textSize = 19f; setPadding(0, 28, 0, 4) })
        query = EditText(this).apply { hint = "Tell the agent what result to maintain"; minLines = 3; gravity = Gravity.TOP }
        continueLatest = CheckBox(this).apply { text = "Continue the latest Session"; isChecked = true }
        root.addView(query); root.addView(continueLatest)
        root.addView(button("Run Agent") {
            val text = query.text.toString().trim()
            if (text.isBlank()) return@button
            if (!graph.secure.agentEnabled) {
                append("Agent is disabled. Turn on ‘Agent enabled’ before running a Query.")
                return@button
            }
            val service = RuntimeClientService.instance ?: run { append("Runtime service is not ready."); return@button }
            service.submitQuery(text, if (continueLatest.isChecked) latestSession else null)
            append("You: $text")
            query.text.clear()
            refreshState()
        })

        root.addView(TextView(this).apply { text = "OS registration and permissions"; textSize = 19f; setPadding(0, 28, 0, 8) })
        root.addView(horizontal(
            button("Permissions") { showPermissionDashboard() },
            button("Files access") { showFileAccessSettings() },
            button("Accessibility") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
        ))
        root.addView(horizontal(
            button("Notifications") { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) },
            button("Assistant") { requestAssistantRole() },
        ))
        root.addView(horizontal(
            button("Refresh tools") { RuntimeClientService.instance?.refreshCapabilities(); refreshState() },
            button("Resume runtime") { graph.broker.setEmergencyStopped(false); RuntimeClientService.start(this); append("Runtime resume requested.") },
        ))

        root.addView(TextView(this).apply { text = "Session output"; textSize = 19f; setPadding(0, 28, 0, 8) })
        log = TextView(this).apply {
            text = "No model output yet.\n"
            setTextIsSelectable(true)
            setPadding(20, 20, 20, 20)
            setBackgroundColor(Color.WHITE)
        }
        root.addView(log, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return ScrollView(this).apply { addView(root) }
    }

    private fun attachRuntime(attempt: Int = 0) {
        val service = RuntimeClientService.instance
        if (service != null) {
            service.addListener(this)
            status.text = "Runtime: ${service.status}\n${graph.secure.endpoint}"
        } else if (attempt < 20) {
            status.postDelayed({ attachRuntime(attempt + 1) }, 150)
        }
    }

    private fun refreshState() {
        if (::activation.isInitialized && activation.isChecked != graph.secure.agentEnabled) {
            activation.isChecked = graph.secure.agentEnabled
        }
        latestSession = latestSession ?: graph.store.sessions().optJSONObject(0)?.optString("session_id")?.takeIf(String::isNotBlank)
        val discovery = graph.appFunctions.lastDiscoveryError?.let { "\nAppFunctions: blocked by Android (${it.take(160)})" }.orEmpty()
        catalog.text = "Capabilities: ${graph.staticCatalog.descriptors().size + org.osnative.agent.broker.StaticCapabilityCatalog.CONTROL_TOOL_NAMES.size} fixed/conditional + ${graph.appFunctions.descriptors().size} dynamically discovered AppFunctions$discovery\nLatest Session: ${latestSession ?: "none"}"
    }

    private fun confirmClearRunState() {
        AlertDialog.Builder(this)
            .setTitle("Clear Agent test state?")
            .setMessage("This disables activation and clears Session references, monitors, pending messages, grants, questions, artifacts, and Android audit rows. Pairing and Android permissions stay intact; computer trajectories are preserved.")
            .setPositiveButton("Clear") { _, _ ->
                graph.clearRunState()
                RuntimeClientService.instance?.clearRuntimeSessions()
                latestSession = null
                query.text.clear()
                log.text = "Test state cleared. Computer trajectories were preserved.\n"
                refreshState()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showFileAccessSettings() {
        if (Build.VERSION.SDK_INT < 30) return
        AlertDialog.Builder(this).setTitle("Shared file management: " + if (org.osnative.agent.storage.SharedStorageAccess(this).granted) "enabled" else "disabled")
            .setMessage("Allow OS-native Agent to search, read and save shared files such as Downloads and Documents. Other Apps' private storage remains protected. Android controls this permission; you can turn it off at any time.")
            .setPositiveButton("Open Android settings") { _, _ ->
                startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    android.net.Uri.parse("package:$packageName")))
            }.setNegativeButton("Cancel", null).show()
    }

    private fun showPermissionDashboard() {
        val missing = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED) missing += Manifest.permission.ACCESS_LOCAL_NETWORK
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) missing += Manifest.permission.POST_NOTIFICATIONS
        if (checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) missing += Manifest.permission.ACCESS_COARSE_LOCATION
        if (checkSelfPermission(Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) missing += Manifest.permission.CALL_PHONE
        if (checkSelfPermission(Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED) missing += Manifest.permission.READ_CALENDAR
        if (checkSelfPermission(Manifest.permission.WRITE_CALENDAR) != PackageManager.PERMISSION_GRANTED) missing += Manifest.permission.WRITE_CALENDAR
        if (checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) missing += Manifest.permission.READ_CONTACTS
        if (checkSelfPermission(Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) missing += Manifest.permission.READ_SMS
        if (checkSelfPermission(Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) missing += Manifest.permission.SEND_SMS
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) != PackageManager.PERMISSION_GRANTED) missing += Manifest.permission.READ_MEDIA_IMAGES
        AlertDialog.Builder(this)
            .setTitle("Android-enforced access")
            .setMessage("Runtime permissions are granted by Android. Calendar, Contacts, Phone, SMS, Photos, location, notifications, and local-network access remain independently gated. SMS permissions can also depend on the Android role/build policy. Shared file management (All files access), exact alarms, notification access, Accessibility, Assistant role, background location, and Write Settings remain separate system surfaces. The Agent cannot grant them itself.")
            .setPositiveButton(if (missing.isEmpty()) "Open app settings" else "Request runtime permissions") { _, _ ->
                if (missing.isEmpty()) startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:$packageName")))
                else requestPermissions(missing.toTypedArray(), REQUEST_PERMISSIONS)
            }
            .setNegativeButton("Close", null)
            .setNeutralButton("Files access") { _, _ -> showFileAccessSettings() }
            .show()
    }

    private fun requestAssistantRole() {
        val role = getSystemService(RoleManager::class.java)
        if (role.isRoleAvailable(RoleManager.ROLE_ASSISTANT) && !role.isRoleHeld(RoleManager.ROLE_ASSISTANT)) {
            startActivityForResult(role.createRequestRoleIntent(RoleManager.ROLE_ASSISTANT), REQUEST_ASSISTANT)
        } else append("Assistant role is already active or unavailable on this build.")
    }

    private fun consumeIngress(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            @Suppress("DEPRECATION") val shared = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
            if (::query.isInitialized) query.setText(shared)
        }
    }

    private fun append(value: String) { log.append("${value.take(4_000)}\n") }
    private fun button(label: String, action: () -> Unit) = Button(this).apply { text = label; setOnClickListener { action() } }
    private fun horizontal(vararg views: View): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        views.forEach { addView(it, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)) }
    }

    companion object {
        @Volatile var foreground: Boolean = false
        private const val REQUEST_PERMISSIONS = 37003
        private const val REQUEST_ASSISTANT = 37004
    }
}
