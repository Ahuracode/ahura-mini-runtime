package com.ahura.miniruntime.executor

/**
 * Result of one command. This is the stable data class the agent layer sees.
 *
 * @param stdout   standard output, UTF-8, possibly truncated (see [BusyBoxExecutor.TRUNCATION_MARKER])
 * @param stderr   standard error, UTF-8, possibly truncated
 * @param exitCode process exit code 0..255, or 128+signal when killed by a signal,
 *                 124 on timeout, 126/127 for "not run" (confirmation denied, spawn failure)
 * @param duration wall time in milliseconds
 * @param success  true only when exitCode == 0 and the command was neither cancelled nor timed out
 */
data class ExecutionResult(
    val stdout: String,
    val stderr: String,
    val exitCode: Int,
    val duration: Long,
    val success: Boolean,
)

/** Which pipe a chunk of streamed output came from. */
enum class StreamKind { STDOUT, STDERR }

/** Optional observer for streaming execution. All methods have empty defaults. */
interface ExecutionListener {
    fun onStart(processId: Int) {}
    fun onOutput(processId: Int, stream: StreamKind, text: String) {}
    fun onFinish(processId: Int, result: ExecutionResult) {}
}

/** Handle of a command that was started with one of the `*Streaming` methods. */
interface ExecutionHandle {
    /** OS process id of the BusyBox process that leads the command's process group. -1 if never started. */
    val processId: Int
    val timedOut: Boolean
    val cancelled: Boolean
    /** Ask the executor to stop the whole process group (SIGTERM, then SIGKILL after a grace period). */
    fun cancel()
    /** Wait for the command to finish and return its result. Safe to call more than once. */
    fun await(): ExecutionResult
}

/**
 * The command executor of Ahura Mini Runtime.
 *
 * The agent talks only to this interface. It never needs a terminal UI.
 * All commands run as BusyBox applets or BusyBox ash scripts started from the
 * app's read-only native library directory.
 */
interface RuntimeExecutor {
    /** Run one program with arguments, e.g. `execute(listOf("ls", "-la"))`. */
    fun execute(
        command: List<String>,
        workingDirectory: String? = null,
        environment: Map<String, String>? = null,
        timeout: Long = 0L,
    ): ExecutionResult

    /** Run a script with BusyBox ash: `executeShell("ls -la && pwd", workspace, 10_000)`. */
    fun executeShell(
        script: String,
        workingDirectory: String? = null,
        timeout: Long = 0L,
    ): ExecutionResult

    /** Cancel the command with this process id (see [ExecutionHandle.processId]). */
    fun cancel(processId: Int)

    /** Like [execute] but returns at once and streams output to [listener]. */
    fun executeStreaming(
        command: List<String>,
        workingDirectory: String? = null,
        environment: Map<String, String>? = null,
        timeout: Long = 0L,
        listener: ExecutionListener? = null,
    ): ExecutionHandle

    /** Like [executeShell] but returns at once and streams output to [listener]. */
    fun executeShellStreaming(
        script: String,
        workingDirectory: String? = null,
        timeout: Long = 0L,
        listener: ExecutionListener? = null,
    ): ExecutionHandle
}
