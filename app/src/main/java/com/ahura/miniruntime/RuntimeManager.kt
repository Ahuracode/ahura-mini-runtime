package com.ahura.miniruntime

import android.content.Context
import com.ahura.miniruntime.agent.AgentBackend
import com.ahura.miniruntime.agent.AgentRuntime
import com.ahura.miniruntime.agent.PiCompatibility
import com.ahura.miniruntime.agent.UnavailableAgentBackend
import com.ahura.miniruntime.agent.Workspace
import com.ahura.miniruntime.executor.BusyBoxExecutor
import com.ahura.miniruntime.executor.CommandLogger
import com.ahura.miniruntime.executor.CommandPolicy
import com.ahura.miniruntime.executor.ConfirmationHandler
import com.ahura.miniruntime.executor.EnvironmentManager
import com.ahura.miniruntime.executor.GuardedRuntimeExecutor
import com.ahura.miniruntime.executor.ProcessManager
import com.ahura.miniruntime.executor.RuntimeExecutor
import com.ahura.miniruntime.executor.RuntimeInfo
import com.ahura.miniruntime.executor.RuntimeLimits
import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * App-side entry point of the runtime. It owns the single BusyBox executor, the
 * workspace and the guarded views that the UI, the background service/worker and the
 * agent use.
 *
 * Wiring (Android Native App -> Runtime Manager -> Command Executor -> BusyBox ARM64 -> Workspace):
 *
 *     MainActivity / RuntimeTaskService / RuntimeJobWorker
 *        -> RuntimeManager
 *           -> uiExecutor / serviceExecutor / agentExecutor (GuardedRuntimeExecutor: policy, limits, log)
 *              -> BusyBoxExecutor (streaming, timeout, cancel, process groups)
 *                 -> libahura_proc.so (fork/exec/kill) + libahura_busybox.so (nativeLibraryDir)
 *                    -> /data/data/com.ahura.miniruntime/files/workspace
 */
class RuntimeManager private constructor(context: Context) {

    val appContext: Context = context.applicationContext
    val nativeLibDir: String = appContext.applicationInfo.nativeLibraryDir
    val busyboxPath: String = File(nativeLibDir, BUSYBOX_LIB).absolutePath
    val workspace: File = File(appContext.filesDir, "workspace")
    val environment = EnvironmentManager(nativeLibDir, busyboxPath, workspace)
    val limits: RuntimeLimits = loadLimits(appContext)
    val processManager = ProcessManager(limits.maxConcurrent)
    val executor = BusyBoxExecutor(environment, processManager, limits.maxOutputBytes, limits.killGraceMs)
    val logger = CommandLogger(File(workspace, ".ahura/logs/commands.log"), limits.logMaxBytes)
    val policy = CommandPolicy(workspace)
    val workspaceTools = Workspace(workspace)
    val coreApplets: List<String> = loadApplets(appContext)
    val modules = ModuleManager(appContext)

    /** Set by the UI: asks the user to confirm a destructive or out-of-workspace command. */
    @Volatile
    var confirmationHandler: ConfirmationHandler? = null

    val uiExecutor: GuardedRuntimeExecutor
    val agentExecutor: GuardedRuntimeExecutor
    val serviceExecutor: GuardedRuntimeExecutor
    val agent: AgentRuntime
    val agentBackend: AgentBackend

    /** Non-null when the runtime cannot work on this device; shown in the UI. */
    var initError: String? = null
        private set
    val appletLinksReady: Boolean

    init {
        environment.prepareWorkspace(coreApplets)
        ensureAgentsFile()
        appletLinksReady = coreApplets.all { environment.hasAppletLink(it) }

        val busyboxFile = File(busyboxPath)
        initError = when {
            !busyboxFile.isFile -> "BusyBox native library not found at $busyboxPath"
            !RuntimeInfo.isNativeProcessAvailable() -> "JNI helper libahura_proc.so failed to load: ${RuntimeInfo.nativeLoadError()}"
            !appletLinksReady -> "Could not create applet links in ${environment.binDir}"
            else -> null
        }

        val ask = ConfirmationHandler { request -> confirmationHandler?.confirm(request) ?: false }
        uiExecutor = GuardedRuntimeExecutor(executor, limits, policy, workspace, logger, ask, "ui")
        agentExecutor = GuardedRuntimeExecutor(executor, limits, policy, workspace, logger, ask, "agent")
        // Background work has no UI to ask: destructive or out-of-workspace commands are refused.
        serviceExecutor = GuardedRuntimeExecutor(executor, limits, policy, workspace, logger, null, "service")
        agent = AgentRuntime(agentExecutor, workspaceTools)
        agentBackend = UnavailableAgentBackend("pi", PiCompatibility.DEFAULT_UNAVAILABLE_NOTE)
    }

    /** The executor the agent layer uses. Callable from Kotlin without any UI. */
    fun executorForAgent(): RuntimeExecutor = agentExecutor

    fun busyboxBytes(): Long = File(busyboxPath).length()

    fun busyboxSha256(): String = try {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        File(busyboxPath).inputStream().use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    } catch (e: Exception) {
        "unavailable"
    }

    fun statusText(): String = buildString {
        appendLine("Ahura Mini Runtime 1.0.0 (arm64-v8a)")
        appendLine("Runtime: " + (initError ?: "ready"))
        appendLine("BusyBox: ${File(busyboxPath).name}, ${busyboxBytes()} bytes, ${coreApplets.size} applets")
        appendLine("BusyBox path: $busyboxPath")
        appendLine("Workspace: ${workspace.canonicalPath}")
        appendLine("Limits: ${limits.maxConcurrent} concurrent, ${limits.defaultTimeoutMs / 1000}s default timeout, ${limits.maxTimeoutMs / 1000}s max, ${limits.maxOutputBytes / 1024}KB output cap")
        appendLine("Active commands: ${processManager.activeCount()}")
        appendLine(modules.summary())
        appendLine("Pi agent: ${if (agentBackend.isAvailable()) "available" else "not embedded (see README)"}")
    }.trimEnd()

    private fun ensureAgentsFile() {
        val target = File(workspace, "AGENTS.md")
        if (target.exists()) return
        try {
            appContext.assets.open("runtime/AGENTS.md").use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
        } catch (_: IOException) {
        }
    }

    companion object {
        const val BUSYBOX_LIB = "libahura_busybox.so"

        @Volatile
        private var instance: RuntimeManager? = null

        fun get(context: Context): RuntimeManager =
            instance ?: synchronized(this) {
                instance ?: RuntimeManager(context).also { instance = it }
            }

        /** Convenience for agent code: `RuntimeManager.executorForAgent(context).executeShell(...)`. */
        fun executorForAgent(context: Context): RuntimeExecutor = get(context).executorForAgent()

        private fun loadApplets(context: Context): List<String> = try {
            context.assets.open("runtime/applets.txt").bufferedReader(Charsets.UTF_8).use { reader ->
                reader.readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
            }
        } catch (e: IOException) {
            emptyList()
        }

        private fun loadLimits(context: Context): RuntimeLimits {
            val defaults = RuntimeLimits()
            return try {
                val text = context.assets.open("runtime/runtime-defaults.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
                val o = JSONObject(text)
                RuntimeLimits(
                    maxOutputBytes = o.optInt("maxOutputBytes", defaults.maxOutputBytes),
                    maxConcurrent = o.optInt("maxConcurrent", defaults.maxConcurrent),
                    defaultTimeoutMs = o.optLong("defaultTimeoutMs", defaults.defaultTimeoutMs),
                    maxTimeoutMs = o.optLong("maxTimeoutMs", defaults.maxTimeoutMs),
                    killGraceMs = o.optLong("killGraceMs", defaults.killGraceMs),
                    maxScriptBytes = o.optInt("maxScriptBytes", defaults.maxScriptBytes),
                    logMaxBytes = o.optLong("logMaxBytes", defaults.logMaxBytes),
                )
            } catch (e: Exception) {
                defaults
            }
        }
    }
}
