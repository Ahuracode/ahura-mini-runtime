package com.ahura.miniruntime.agent

import java.io.File

/** Streamed events of an agent run. The shape is independent of any agent implementation. */
sealed class AgentEvent {
    data class Text(val text: String) : AgentEvent()
    data class ToolCall(val name: String, val arguments: Map<String, Any?>) : AgentEvent()
    data class ToolResult(val name: String, val content: String, val isError: Boolean) : AgentEvent()
    data class Error(val message: String) : AgentEvent()
    object Done : AgentEvent()
}

/** What an agent backend needs from the runtime: tools, workspace and system prompt. */
interface AgentHost {
    val workspaceRoot: File
    val tools: List<ToolSpec>
    val systemPrompt: String
}

/**
 * The agent layer sits behind this interface so the runtime core never depends on an
 * agent implementation. An optional module can provide one; the core app ships with
 * [UnavailableAgentBackend] only.
 */
interface AgentBackend {
    val id: String
    fun isAvailable(): Boolean
    /** Human-readable explanation of whether and how this backend can run on this device. */
    fun availabilityNote(): String
    /** Connect the backend to the runtime's tools. Returns false when it cannot run. */
    fun start(host: AgentHost): Boolean
    /** Send a user prompt. Events go to [onEvent]. Returns false when the backend is not running. */
    fun prompt(text: String, onEvent: (AgentEvent) -> Unit): Boolean
    fun cancel() {}
    fun close() {}
}

/** Default backend: there is no agent runtime bundled in the core APK. */
class UnavailableAgentBackend(
    override val id: String,
    private val note: String,
) : AgentBackend {
    override fun isAvailable(): Boolean = false
    override fun availabilityNote(): String = note
    override fun start(host: AgentHost): Boolean = false
    override fun prompt(text: String, onEvent: (AgentEvent) -> Unit): Boolean {
        onEvent(AgentEvent.Error(note))
        onEvent(AgentEvent.Done)
        return false
    }
}

/**
 * Facts about the upstream Pi agent that this integration is based on.
 *
 * Pi is a TypeScript/ESM agent for Node.js >= 22.19 (or Bun). Its SDK embeds in a Node
 * process (`createAgentSession`), its RPC mode speaks JSONL over stdin/stdout
 * (`pi --mode rpc`), and its own single-file binary is built with `bun build --compile`.
 * None of that runs on an Android app without shipping a JavaScript engine.
 *
 * The core runtime therefore does NOT embed Pi and does NOT ship Node. What it provides:
 *   - Pi-compatible tools (see [AgentRuntime.tools]) with the same names and argument
 *     shapes as Pi's built-in bash/read/write/edit (plus ls/grep/find),
 *   - an [AgentBackend] seam for an optional Pi module,
 *   - docs/PI_COMPATIBILITY.md with the exact integration options and their limits.
 */
object PiCompatibility {
    const val PI_REPOSITORY = "https://github.com/Ahuracode/pi"
    const val PI_STUDIED_COMMIT = "19a8124adb82c6f4f1b8a4665a8e2fe6110ee825"
    const val PI_REQUIRES = "Node.js >= 22.19 (or Bun); packages are ESM TypeScript using node:fs and child_process"
    const val PI_EMBEDDED_IN_CORE = false

    /** Pi tool names that the runtime mirrors. */
    val PI_BUILTIN_TOOLS = listOf("read", "bash", "edit", "write")
    val RUNTIME_TOOLS = listOf("bash", "read", "write", "edit", "ls", "grep", "find")

    /** Availability note shown on the device and returned by the default backend. */
    val DEFAULT_UNAVAILABLE_NOTE =
        "No Pi agent is bundled in the core APK. Pi (commit ${PI_STUDIED_COMMIT.take(7)}) needs Node.js 22.19+ or Bun; " +
            "the core runtime ships no JavaScript engine. Add an optional Pi module and register it as an AgentBackend."
}
