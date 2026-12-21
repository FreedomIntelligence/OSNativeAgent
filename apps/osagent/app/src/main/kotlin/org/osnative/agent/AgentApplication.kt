package org.osnative.agent

import android.app.Application
import android.app.NotificationManager
import android.content.Context
import org.osnative.agent.appfunctions.AppFunctionsRegistry
import org.osnative.agent.broker.StaticCapabilityCatalog
import org.osnative.agent.broker.SystemCapabilityExecutor
import org.osnative.agent.broker.ToolBroker
import org.osnative.agent.monitor.MonitorRegistry
import org.osnative.agent.runtime.RuntimeClientService
import org.osnative.agent.sandbox.SandboxClient
import org.osnative.agent.security.SecureSettings
import org.osnative.agent.storage.AgentStore
import org.osnative.agent.storage.ArtifactStore
import org.osnative.agent.ui.TrustedActionCoordinator
import org.osnative.agent.ui.TaskConfirmationWaivers

class AgentApplication : Application() {
    lateinit var graph: AgentGraph
        private set

    override fun onCreate() {
        super.onCreate()
        val secure = SecureSettings(this)
        val store = AgentStore(this, secure)
        val artifacts = ArtifactStore(this, secure)
        val monitors = MonitorRegistry(this, store) { secure.agentEnabled }
        val staticCatalog = StaticCapabilityCatalog(this)
        val sandbox = SandboxClient(this)
        lateinit var appFunctions: AppFunctionsRegistry
        lateinit var broker: ToolBroker
        val system = SystemCapabilityExecutor(
            this,
            store,
            artifacts,
            monitors,
            sandbox,
        ) { sessionId, all ->
            if (all) store.removeAllMonitors() else store.removeMonitors(sessionId)
            if (all) RuntimeClientService.stop(this)
        }
        appFunctions = AppFunctionsRegistry(this) { if (::graph.isInitialized) graph.onCapabilitiesChanged() }
        broker = ToolBroker(store, staticCatalog, appFunctions, monitors, system)
        graph = AgentGraph(this, secure, store, artifacts, monitors, staticCatalog, appFunctions, system, broker)
        broker.setAgentEnabled(secure.agentEnabled)
        Thread { appFunctions.start(); graph.onCapabilitiesChanged() }.start()
    }
}

class AgentGraph(
    private val context: Context,
    val secure: SecureSettings,
    val store: AgentStore,
    val artifacts: ArtifactStore,
    val monitors: MonitorRegistry,
    val staticCatalog: StaticCapabilityCatalog,
    val appFunctions: AppFunctionsRegistry,
    val system: SystemCapabilityExecutor,
    val broker: ToolBroker,
) {
    fun onCapabilitiesChanged() {
        RuntimeClientService.instance?.publishCapabilities()
    }

    fun setAgentEnabled(value: Boolean) {
        secure.agentEnabled = value
        broker.setAgentEnabled(value)
    }

    fun clearRunState() {
        setAgentEnabled(false)
        TrustedActionCoordinator.cancelAll(context)
        TaskConfirmationWaivers.clear()
        context.getSystemService(NotificationManager::class.java).cancelAll()
        store.clearRunState()
        artifacts.clearAll()
        monitors.clearTransientState()
        broker.clearRunState()
    }
}
