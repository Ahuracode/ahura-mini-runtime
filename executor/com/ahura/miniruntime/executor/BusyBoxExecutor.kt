package com.ahura.miniruntime.executor

import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.jvm.Volatile

/**
 * Runs BusyBox applets and BusyBox ash scripts directly on the Android kernel.
 *
 * How a command starts:
 *   1. `libahura_proc.so` (JNI) forks and `execve`s `nativeLibraryDir/libahura_busybox.so`.
 *   2. argv[0] is `busybox`, `sh` or `ls` etc. BusyBox uses argv[0] to pick the applet,
 *      so no copy of the binary is needed outside the native library directory.
 *   3. stdin is /dev/null. stdout and stderr come back through two separate pipes.
 *   4. The child is a session and process-group leader (setsid), so cancel/timeout
 *      kill the whole command tree with `kill(-pid, SIGTERM)` then `SIGKILL`.
 *
 * Nothing is ever written to disk to make it executable. On Android 10+ that would
 * be blocked by W^X (execve of files in app-home directories is denied).
 */
class BusyBoxExecutor(
    private val environment: EnvironmentManager,
    val processManager: ProcessManager = ProcessManager(),
    private val maxOutputBytes: Int = DEFAULT_MAX_OUTPUT_BYTES,
    private val killGraceMs: Long = 300L,
    private val pipeDrainMs: Long = 500L,
) : RuntimeExecutor {

    init {
        require(maxOutputBytes > 0) { "maxOutputBytes must be positive" }
        require(killGraceMs >= 0L) { "killGraceMs must not be negative" }
    }

    override fun execute(
        command: List<String>,
        workingDirectory: String?,
        environment: Map<String, String>?,
        timeout: Long,
    ): ExecutionResult = executeStreaming(command, workingDirectory, environment, timeout, null).await()

    override fun executeShell(
        script: String,
        workingDirectory: String?,
        timeout: Long,
    ): ExecutionResult = executeShellStreaming(script, workingDirectory, timeout, null).await()

    override fun cancel(processId: Int) {
        processManager.cancel(processId)
    }

    override fun executeStreaming(
        command: List<String>,
        workingDirectory: String?,
        environment: Map<String, String>?,
        timeout: Long,
        listener: ExecutionListener?,
    ): ExecutionHandle {
        if (command.isEmpty()) return FailedHandle(failure("empty command", NOT_RUN_EXIT_CODE), listener)
        if (command.any { it.contains('\u0000') }) return FailedHandle(failure("command contains a NUL byte", NOT_RUN_EXIT_CODE), listener)
        // argv[0] = "busybox": BusyBox then treats argv[1] as the applet name.
        val argv = arrayOf("busybox") + command
        return start(argv, command.joinToString(" "), workingDirectory, environment, timeout, listener)
    }

    override fun executeShellStreaming(
        script: String,
        workingDirectory: String?,
        timeout: Long,
        listener: ExecutionListener?,
    ): ExecutionHandle {
        if (script.contains('\u0000')) return FailedHandle(failure("script contains a NUL byte", NOT_RUN_EXIT_CODE), listener)
        // argv[0] = "sh": BusyBox dispatches the ash applet, the script goes through -c.
        return start(arrayOf("sh", "-c", script), script, workingDirectory, null, timeout, listener)
    }

    private fun start(
        argv: Array<String>,
        description: String,
        workingDirectory: String?,
        extraEnv: Map<String, String>?,
        timeoutMs: Long,
        listener: ExecutionListener?,
    ): ExecutionHandle {
        if (!NativeProcess.isAvailable) {
            return FailedHandle(
                failure("native process helper is not available: ${NativeProcess.loadFailure()?.message}", 126),
                listener,
            )
        }
        val cwd = try {
            environment.resolveWorkingDirectory(workingDirectory)
        } catch (e: Exception) {
            return FailedHandle(failure(e.message ?: "invalid working directory", 126), listener)
        }
        val envp = try {
            environment.buildEnvironment(extraEnv, cwd.path).toTypedArray()
        } catch (e: Exception) {
            return FailedHandle(failure("invalid environment: ${e.message}", 126), listener)
        }
        val spawned = try {
            NativeProcess.spawn(environment.busyboxPath, argv, envp, cwd.path)
        } catch (t: Throwable) {
            return FailedHandle(failure("cannot start busybox (${environment.busyboxPath}): ${t.message}", 126), listener)
        }
        val pid = spawned[0] as Int
        val stdoutStream = FileInputStream(spawned[1] as FileDescriptor)
        val stderrStream = FileInputStream(spawned[2] as FileDescriptor)
        val running = RunningCommand(pid, description, stdoutStream, stderrStream, listener)
        if (!processManager.tryRegister(running)) {
            NativeProcess.killGroup(pid, NativeProcess.SIGKILL)
            try {
                NativeProcess.waitFor(pid)
            } catch (_: Throwable) {
            }
            closeQuietly(stdoutStream)
            closeQuietly(stderrStream)
            return FailedHandle(failure("too many concurrent commands (limit ${processManager.maxConcurrent})", 126), listener)
        }
        running.begin(timeoutMs)
        return running
    }

    private inner class RunningCommand(
        override val pid: Int,
        override val command: String,
        private val outStream: InputStream,
        private val errStream: InputStream,
        private val listener: ExecutionListener?,
    ) : ExecutionHandle, ProcessManager.ManagedProcess {

        override val processId: Int get() = pid
        override val startedAtMs: Long = System.currentTimeMillis()
        private val startedNanos: Long = System.nanoTime()

        private val cancelledFlag = AtomicBoolean(false)
        private val timedOutFlag = AtomicBoolean(false)
        private val finished = AtomicBoolean(false)
        private val done = CountDownLatch(1)
        private val lock = Any()
        private val stdoutBuf = StringBuilder()
        private val stderrBuf = StringBuilder()
        // Per-stream caps: the documented limit is "256 KiB per stream", so stdout and
        // stderr must each be bounded independently rather than sharing one pool.
        private var stdoutBytes = 0
        private var stderrBytes = 0
        private var stdoutTruncated = false
        private var stderrTruncated = false

        @Volatile
        private var outThread: Thread? = null
        @Volatile
        private var errThread: Thread? = null

        @Volatile
        private var result: ExecutionResult? = null

        override val timedOut: Boolean get() = timedOutFlag.get()
        override val cancelled: Boolean get() = cancelledFlag.get()

        fun begin(timeoutMs: Long) {
            listener?.onStart(pid)
            outThread = startThread("ahura-out-$pid") { pump(outStream, StreamKind.STDOUT) }
            errThread = startThread("ahura-err-$pid") { pump(errStream, StreamKind.STDERR) }
            if (timeoutMs > 0L) {
                startThread("ahura-timeout-$pid") {
                    try {
                        Thread.sleep(timeoutMs)
                    } catch (_: InterruptedException) {
                        return@startThread
                    }
                    if (finished.get()) return@startThread
                    timedOutFlag.set(true)
                    NativeProcess.killGroup(pid, NativeProcess.SIGTERM)
                    try {
                        Thread.sleep(killGraceMs)
                    } catch (_: InterruptedException) {
                        return@startThread
                    }
                    if (!finished.get()) NativeProcess.killGroup(pid, NativeProcess.SIGKILL)
                }
            }
            startThread("ahura-wait-$pid") { finish() }
        }

        private fun pump(stream: InputStream, kind: StreamKind) {
            try {
                InputStreamReader(stream, Charsets.UTF_8).use { reader ->
                    val buffer = CharArray(4096)
                    while (true) {
                        val n = reader.read(buffer)
                        if (n < 0) break
                        if (n > 0) emit(kind, String(buffer, 0, n))
                    }
                }
            } catch (_: IOException) {
                // Stream closed during shutdown.
            }
        }

        private fun emit(kind: StreamKind, text: String) {
            var toSend: String? = null
            synchronized(lock) {
                val truncated = if (kind == StreamKind.STDOUT) stdoutTruncated else stderrTruncated
                if (truncated) return
                val bytes = text.toByteArray(Charsets.UTF_8).size
                val used = if (kind == StreamKind.STDOUT) stdoutBytes else stderrBytes
                val remaining = maxOutputBytes - used
                if (bytes <= remaining) {
                    if (kind == StreamKind.STDOUT) stdoutBytes += bytes else stderrBytes += bytes
                    append(kind, text)
                    toSend = text
                } else {
                    val kept = takeUtf8Bytes(text, remaining)
                    if (kept.isNotEmpty()) {
                        if (kind == StreamKind.STDOUT) stdoutBytes += kept.toByteArray(Charsets.UTF_8).size else stderrBytes += kept.toByteArray(Charsets.UTF_8).size
                        append(kind, kept)
                    }
                    append(kind, TRUNCATION_MARKER)
                    if (kind == StreamKind.STDOUT) stdoutTruncated = true else stderrTruncated = true
                    toSend = kept + TRUNCATION_MARKER
                }
            }
            toSend?.let { listener?.onOutput(pid, kind, it) }
        }

        private fun append(kind: StreamKind, text: String) {
            if (kind == StreamKind.STDOUT) stdoutBuf.append(text) else stderrBuf.append(text)
        }

        private fun finish() {
            val exit = NativeProcess.waitFor(pid)
            finished.set(true)
            // Stop background children of this command, so nothing outlives the call and
            // the pipes close even if a child held them open.
            NativeProcess.killGroup(pid, NativeProcess.SIGKILL)
            // The children are dead, so all write-ends of the pipes are closed and the pump
            // threads will hit EOF. Join them so any in-flight output is drained before we
            // snapshot the buffers; bounded by pipeDrainMs so we never hang on a stuck reader.
            outThread?.join(pipeDrainMs)
            errThread?.join(pipeDrainMs)
            closeQuietly(outStream)
            closeQuietly(errStream)

            val exitCode = when {
                timedOutFlag.get() -> TIMEOUT_EXIT_CODE
                // A user requestCancel() always wins over the raw exit code (a SIGTERM'd process
                // would otherwise surface as 143 or 0 depending on the race with exit()).
                cancelledFlag.get() -> CANCEL_EXIT_CODE
                exit < 0 -> 1
                else -> exit
            }
            val finishedResult: ExecutionResult
            synchronized(lock) {
                finishedResult = ExecutionResult(
                    stdout = stdoutBuf.toString(),
                    stderr = stderrBuf.toString(),
                    exitCode = exitCode,
                    duration = (System.nanoTime() - startedNanos) / 1_000_000L,
                    success = exitCode == 0 && !cancelledFlag.get() && !timedOutFlag.get(),
                )
            }
            result = finishedResult
            processManager.unregister(pid)
            listener?.onFinish(pid, finishedResult)
            done.countDown()
        }

        override fun requestCancel() {
            if (finished.get()) return
            if (!cancelledFlag.compareAndSet(false, true)) return
            NativeProcess.killGroup(pid, NativeProcess.SIGTERM)
            startThread("ahura-cancel-$pid") {
                try {
                    Thread.sleep(killGraceMs)
                } catch (_: InterruptedException) {
                    return@startThread
                }
                if (!finished.get()) NativeProcess.killGroup(pid, NativeProcess.SIGKILL)
            }
        }

        override fun cancel() = requestCancel()

        override fun await(): ExecutionResult {
            var interrupted = false
            while (true) {
                try {
                    done.await()
                    break
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
            if (interrupted) Thread.currentThread().interrupt()
            return result ?: failure("command ended without a result", 1)
        }
    }

    private class FailedHandle(private val result: ExecutionResult, listener: ExecutionListener?) : ExecutionHandle {
        init {
            listener?.onFinish(-1, result)
        }

        override val processId: Int = -1
        override val timedOut: Boolean = false
        override val cancelled: Boolean = false
        override fun cancel() {}
        override fun await(): ExecutionResult = result
    }

    companion object {
        const val TIMEOUT_EXIT_CODE = 124
        const val NOT_RUN_EXIT_CODE = 126
        const val CANCEL_EXIT_CODE = 130
        const val DEFAULT_MAX_OUTPUT_BYTES = 256 * 1024
        /** Appended to a stream when [maxOutputBytes] is reached. */
        const val TRUNCATION_MARKER = "\n[ahura: output truncated]\n"

        private fun failure(message: String, exitCode: Int): ExecutionResult =
            ExecutionResult(stdout = "", stderr = message + "\n", exitCode = exitCode, duration = 0L, success = false)

        private fun startThread(name: String, body: () -> Unit): Thread {
            val thread = Thread(body, name)
            thread.isDaemon = false
            thread.start()
            return thread
        }

        private fun closeQuietly(stream: InputStream) {
            try {
                stream.close()
            } catch (_: IOException) {
            }
        }

        /** Longest prefix of [text] whose UTF-8 form is at most [maxBytes] bytes. */
        internal fun takeUtf8Bytes(text: String, maxBytes: Int): String {
            if (maxBytes <= 0) return ""
            var bytes = 0
            var i = 0
            while (i < text.length) {
                val cp = text.codePointAt(i)
                val width = when {
                    cp < 0x80 -> 1
                    cp < 0x800 -> 2
                    cp < 0x10000 -> 3
                    else -> 4
                }
                if (bytes + width > maxBytes) break
                bytes += width
                i += Character.charCount(cp)
            }
            return text.substring(0, i)
        }
    }
}
