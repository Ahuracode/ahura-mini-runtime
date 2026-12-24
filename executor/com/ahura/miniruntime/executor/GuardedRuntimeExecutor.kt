package com.ahura.miniruntime.executor

import java.io.File

/**
 * Decorator around [RuntimeExecutor] that adds the agent-facing safety rules:
 *
 *  - timeouts are always set (0 means [RuntimeLimits.defaultTimeoutMs], values are capped),
 *  - command length is limited,
 *  - destructive or out-of-workspace commands need confirmation from [confirmation],
 *  - every command is written to [logger] when one is set.
 *
 * The raw [BusyBoxExecutor] stays available for tests and trusted internal work.
 */
class GuardedRuntimeExecutor(
    private val delegate: RuntimeExecutor,
    private val limits: RuntimeLimits,
    private val policy: CommandPolicy,
    private val workspaceDir: File,
    private val logger: CommandLogger? = null,
    private val confirmation: ConfirmationHandler? = null,
    private val source: String = "app",
) : RuntimeExecutor {

    private fun cwdFor(workingDirectory: String?): File {
        if (workingDirectory.isNullOrBlank()) return workspaceDir
        val candidate = File(workingDirectory)
        return (if (candidate.isAbsolute) candidate else File(workspaceDir, workingDirectory)).absoluteFile
    }

    private fun effectiveTimeout(timeout: Long): Long = when {
        timeout <= 0L -> limits.defaultTimeoutMs
        timeout > limits.maxTimeoutMs -> limits.maxTimeoutMs
        else -> timeout
    }

    override fun execute(
        command: List<String>,
        workingDirectory: String?,
        environment: Map<String, String>?,
        timeout: Long,
    ): ExecutionResult {
        if (command.isEmpty()) return notRun("empty command", workingDirectory)
        val text = command.joinToString(" ")
        return runGuarded(text, workingDirectory) {
            delegate.execute(command, it, environment, effectiveTimeout(timeout))
        }
    }

    override fun executeShell(
        script: String,
        workingDirectory: String?,
        timeout: Long,
    ): ExecutionResult = runGuarded(script, workingDirectory) {
        delegate.executeShell(script, it, effectiveTimeout(timeout))
    }

    override fun cancel(processId: Int) = delegate.cancel(processId)

    override fun executeStreaming(
        command: List<String>,
        workingDirectory: String?,
        environment: Map<String, String>?,
        timeout: Long,
        listener: ExecutionListener?,
    ): ExecutionHandle {
        if (command.isEmpty()) return RefusedHandle(notRunResult("empty command"), listener)
        val text = command.joinToString(" ")
        return startGuarded(text, workingDirectory, listener) { cwd, wrapped ->
            delegate.executeStreaming(command, cwd, environment, effectiveTimeout(timeout), wrapped)
        }
    }

    override fun executeShellStreaming(
        script: String,
        workingDirectory: String?,
        timeout: Long,
        listener: ExecutionListener?,
    ): ExecutionHandle = startGuarded(script, workingDirectory, listener) { cwd, wrapped ->
        delegate.executeShellStreaming(script, cwd, effectiveTimeout(timeout), wrapped)
    }

    // ---------- internals ----------

    private fun runGuarded(commandText: String, workingDirectory: String?, block: (String) -> ExecutionResult): ExecutionResult {
        val cwd = cwdFor(workingDirectory)
        val refusal = checkLimitsAndConfirm(commandText, cwd)
        if (refusal != null) {
            val result = notRunResult(refusal)
            log(commandText, cwd, result, confirmed = false)
            return result
        }
        val result = block(cwd.path)
        log(commandText, cwd, result, confirmed = true)
        return result
    }

    private fun startGuarded(
        commandText: String,
        workingDirectory: String?,
        listener: ExecutionListener?,
        block: (cwd: String, wrapped: ExecutionListener?) -> ExecutionHandle,
    ): ExecutionHandle {
        val cwd = cwdFor(workingDirectory)
        val refusal = checkLimitsAndConfirm(commandText, cwd)
        if (refusal != null) {
            val result = notRunResult(refusal)
            log(commandText, cwd, result, confirmed = false)
            return RefusedHandle(result, listener)
        }
        val wrapped: ExecutionListener? = if (listener == null && logger == null) null else object : ExecutionListener {
            override fun onStart(processId: Int) {
                listener?.onStart(processId)
            }

            override fun onOutput(processId: Int, stream: StreamKind, text: String) {
                listener?.onOutput(processId, stream, text)
            }

            override fun onFinish(processId: Int, result: ExecutionResult) {
                log(commandText, cwd, result, confirmed = true)
                listener?.onFinish(processId, result)
            }
        }
        return block(cwd.path, wrapped)
    }

    /** Returns a refusal reason, or null when the command may run. */
    private fun checkLimitsAndConfirm(commandText: String, cwd: File): String? {
        if (commandText.length > limits.maxScriptBytes) {
            return "command is too long (${commandText.length} characters, limit ${limits.maxScriptBytes})"
        }
        val verdict = policy.assess(commandText, cwd)
        if (!verdict.requiresConfirmation) return null
        val handler = confirmation ?: return "user confirmation required (${verdict.reasons.joinToString("; ")}) but no confirmation handler is available"
        val approved = try {
            handler.confirm(ConfirmationRequest(commandText, cwd.path, verdict.reasons))
        } catch (_: Exception) {
            false
        }
        return if (approved) null else "user confirmation required (${verdict.reasons.joinToString("; ")}) but it was not given"
    }

    private fun notRun(reason: String, workingDirectory: String?): ExecutionResult {
        val cwd = cwdFor(workingDirectory)
        val result = notRunResult(reason)
        log("", cwd, result, confirmed = false)
        return result
    }

    private fun notRunResult(reason: String): ExecutionResult = ExecutionResult(
        stdout = "",
        stderr = "command was not run: $reason\n",
        exitCode = BusyBoxExecutor.NOT_RUN_EXIT_CODE,
        duration = 0L,
        success = false,
    )

    private fun log(commandText: String, cwd: File, result: ExecutionResult, confirmed: Boolean) {
        val sink = logger ?: return
        val truncated = result.stdout.contains(BusyBoxExecutor.TRUNCATION_MARKER) || result.stderr.contains(BusyBoxExecutor.TRUNCATION_MARKER)
        val timedOut = result.exitCode == BusyBoxExecutor.TIMEOUT_EXIT_CODE
        val cancelled = result.exitCode == 130 || result.exitCode == 137 || result.exitCode == 143
        sink.log(
            CommandRecord(
                timestampMs = System.currentTimeMillis(),
                source = source,
                command = commandText,
                workingDirectory = cwd.path,
                exitCode = result.exitCode,
                durationMs = result.duration,
                timedOut = timedOut,
                cancelled = cancelled,
                stdoutBytes = result.stdout.toByteArray(Charsets.UTF_8).size,
                stderrBytes = result.stderr.toByteArray(Charsets.UTF_8).size,
                truncated = truncated,
                confirmed = confirmed,
            ),
        )
    }

    private class RefusedHandle(private val result: ExecutionResult, listener: ExecutionListener?) : ExecutionHandle {
        init {
            listener?.onFinish(-1, result)
        }

        override val processId: Int = -1
        override val timedOut: Boolean = false
        override val cancelled: Boolean = false
        override fun cancel() {}
        override fun await(): ExecutionResult = result
    }
}
