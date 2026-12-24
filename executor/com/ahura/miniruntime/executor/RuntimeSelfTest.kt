package com.ahura.miniruntime.executor

import com.ahura.miniruntime.agent.Workspace
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

data class SelfTestResult(val name: String, val passed: Boolean, val detail: String)

/**
 * On-device self-test of the runtime core. It uses the raw [RuntimeExecutor], so it works
 * the same on the phone (instrumented test, UI button) and on the host JVM (unit test
 * with the host-built BusyBox).
 */
class RuntimeSelfTest(
    private val executor: RuntimeExecutor,
    private val processManager: ProcessManager,
    private val workspace: File,
) {
    fun run(): List<SelfTestResult> {
        val results = ArrayList<SelfTestResult>()
        fun check(name: String, block: () -> Pair<Boolean, String>) {
            results.add(
                try {
                    val (ok, detail) = block()
                    SelfTestResult(name, ok, detail)
                } catch (t: Throwable) {
                    SelfTestResult(name, false, "exception: ${t.javaClass.simpleName}: ${t.message}")
                },
            )
        }

        val root = workspace.canonicalPath
        val runDirName = "selftest-${System.currentTimeMillis()}"
        val runDir = File(workspace, runDirName)
        val testDir = File(runDir, "test")
        executor.execute(listOf("mkdir", "-p", "$runDirName/test"), root)

        try {
            check("busybox --list") {
                val r = executor.execute(listOf("--list"), root)
                val applets = r.stdout.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
                val needed = listOf("sh", "ls", "cp", "mv", "rm", "mkdir", "cat", "grep", "sed", "awk", "find", "xargs", "tar", "gzip", "ps", "sleep")
                val missing = needed.filter { it !in applets }
                (r.exitCode == 0 && missing.isEmpty()) to "exit=${r.exitCode}; ${applets.size} applets" +
                    if (missing.isEmpty()) "" else "; missing: ${missing.joinToString(",")}"
            }
            check("busybox ls -la") {
                val r = executor.execute(listOf("ls", "-la"), root)
                (r.exitCode == 0 && r.stdout.contains(runDirName) && r.stdout.contains(" .bin")) to "exit=${r.exitCode}; ${r.stdout.lines().size} lines"
            }
            check("busybox pwd") {
                val r = executor.execute(listOf("pwd"), root)
                (r.exitCode == 0 && r.stdout.trim() == root) to "pwd -> ${r.stdout.trim()}"
            }
            check("sh -c 'echo Ahura'") {
                val r = executor.executeShell("echo Ahura", root)
                (r.exitCode == 0 && r.success && r.stdout.trim() == "Ahura") to "stdout=${r.stdout.trim()}; exit=${r.exitCode}"
            }
            check("mkdir + cd + touch") {
                val r = executor.executeShell("mkdir -p sub && cd sub && touch file.txt && pwd", testDir.path)
                val expected = File(testDir, "sub").canonicalPath
                val ok = r.exitCode == 0 && r.stdout.trim() == expected && File(testDir, "sub/file.txt").isFile
                ok to "exit=${r.exitCode}; file=${File(testDir, "sub/file.txt").isFile}"
            }
            check("echo Hello > file.txt && cat file.txt") {
                val r = executor.executeShell("echo Hello > file.txt && cat file.txt", File(testDir, "sub").path)
                (r.exitCode == 0 && r.stdout.trim() == "Hello") to "stdout=${r.stdout.trim()}; exit=${r.exitCode}"
            }
            check("find . -type f") {
                val r = executor.executeShell("find . -type f", File(testDir, "sub").path)
                (r.exitCode == 0 && r.stdout.contains("./file.txt")) to "stdout=${r.stdout.trim().replace("\n", " ")}"
            }
            check("separate stdout and stderr") {
                val r = executor.executeShell("echo out; echo err >&2", root)
                (r.exitCode == 0 && r.stdout.trim() == "out" && r.stderr.trim() == "err") to "stdout=${r.stdout.trim()}; stderr=${r.stderr.trim()}"
            }
            check("environment and working directory") {
                val r = executor.execute(listOf("sh", "-c", "echo \$AHURA_WORKSPACE; echo \$MY_VAR"), root, mapOf("MY_VAR" to "hello"))
                val lines = r.stdout.trim().split("\n")
                (r.exitCode == 0 && lines.getOrNull(0) == root && lines.getOrNull(1) == "hello") to "stdout=${lines.joinToString("|")}"
            }
            check("sequential commands") {
                val a = executor.executeShell("echo one > seq.txt", runDir.path)
                val b = executor.executeShell("echo two >> seq.txt", runDir.path)
                val c = executor.executeShell("cat seq.txt", runDir.path)
                (a.success && b.success && c.success && c.stdout.trim() == "one\ntwo") to "stdout=${c.stdout.trim().replace("\n", "|")}"
            }
            check("concurrent commands") {
                val started = System.nanoTime()
                val handles = (1..3).map { n -> executor.executeShellStreaming("sleep 1; echo job$n", runDir.path, 0L, null) }
                val outputs = handles.map { it.await() }
                val elapsedMs = (System.nanoTime() - started) / 1_000_000
                val ok = outputs.all { it.success } &&
                    outputs.mapIndexed { i, r -> r.stdout.trim() == "job${i + 1}" }.all { it } &&
                    elapsedMs < 2500
                ok to "3 x (sleep 1) finished in ${elapsedMs}ms; exit=${outputs.map { it.exitCode }}"
            }
            check("cancel running command") {
                val handle = executor.executeShellStreaming("sleep 30", runDir.path, 0L, null)
                Thread.sleep(250)
                val cancelledViaManager = processManager.cancel(handle.processId)
                val r = handle.await()
                val ok = cancelledViaManager && handle.cancelled && !r.success && r.duration < 5000
                ok to "manager.cancel=$cancelledViaManager; exit=${r.exitCode}; duration=${r.duration}ms"
            }
            check("timeout") {
                val handle = executor.executeShellStreaming("sleep 30", runDir.path, 400L, null)
                val r = handle.await()
                val ok = handle.timedOut && r.exitCode == BusyBoxExecutor.TIMEOUT_EXIT_CODE && !r.success && r.duration < 5000
                ok to "timedOut=${handle.timedOut}; exit=${r.exitCode}; duration=${r.duration}ms"
            }
            check("error handling") {
                val exit = executor.executeShell("exit 7", root)
                val unknown = executor.executeShell("nosuchapplet_ahura", root)
                val ok = exit.exitCode == 7 && !exit.success && !unknown.success && unknown.exitCode == 127 && unknown.stderr.contains("not found")
                ok to "exit7=${exit.exitCode}; unknown=${unknown.exitCode} (${unknown.stderr.trim()})"
            }
            check("workspace boundary") {
                val outside = executor.executeShell("pwd", "/")
                val ws = Workspace(workspace)
                val dotdot = try {
                    ws.resolve("../outside", false)
                    false
                } catch (e: SecurityException) {
                    true
                }
                val link = File(workspace, ".selftest-escape-link")
                var symlinkBlocked = false
                try {
                    Files.deleteIfExists(link.toPath())
                    Files.createSymbolicLink(link.toPath(), File("/").toPath())
                    symlinkBlocked = try {
                        ws.resolve(".selftest-escape-link/etc", false)
                        false
                    } catch (e: SecurityException) {
                        true
                    }
                } finally {
                    Files.deleteIfExists(link.toPath())
                }
                val ok = outside.exitCode != 0 && outside.stderr.contains("workspace") && dotdot && symlinkBlocked
                ok to "cwd outside -> exit=${outside.exitCode}; '..' blocked=$dotdot; symlink escape blocked=$symlinkBlocked"
            }
            check("streaming listener") {
                val chunks = StringBuilder()
                val done = CountDownLatch(1)
                val handle = executor.executeShellStreaming(
                    "echo first; echo second",
                    root,
                    0L,
                    object : ExecutionListener {
                        override fun onOutput(processId: Int, stream: StreamKind, text: String) {
                            chunks.append(text)
                        }

                        override fun onFinish(processId: Int, result: ExecutionResult) {
                            done.countDown()
                        }
                    },
                )
                val r = handle.await()
                val ok = done.await(2, TimeUnit.SECONDS) && r.success && chunks.toString().trim() == "first\nsecond"
                ok to "streamed=${chunks.toString().trim().replace("\n", "|")}"
            }
        } finally {
            executor.execute(listOf("rm", "-r", runDirName), root)
        }
        return results
    }

    companion object {
        fun render(results: List<SelfTestResult>): String = buildString {
            for (r in results) appendLine((if (r.passed) "[PASS] " else "[FAIL] ") + r.name + " - " + r.detail)
            val passed = results.count { it.passed }
            appendLine("Self-test: $passed/${results.size} passed")
        }.trimEnd()
    }
}
