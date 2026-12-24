package com.ahura.miniruntime

import com.ahura.miniruntime.executor.BusyBoxExecutor
import com.ahura.miniruntime.executor.EnvironmentManager
import com.ahura.miniruntime.executor.ExecutionListener
import com.ahura.miniruntime.executor.ExecutionResult
import com.ahura.miniruntime.executor.ProcessManager
import com.ahura.miniruntime.executor.RuntimeSelfTest
import com.ahura.miniruntime.executor.StreamKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Collections

/** Runs the real executor, the real native spawn helper and the host-built BusyBox on the JVM. */
class ExecutorHostTest {

    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var workspace: File
    private lateinit var env: EnvironmentManager
    private lateinit var processes: ProcessManager
    private lateinit var executor: BusyBoxExecutor

    @Before
    fun setUp() {
        workspace = temp.newFolder("workspace").canonicalFile
        env = HostFixture.environment(workspace)
        processes = ProcessManager(4)
        executor = BusyBoxExecutor(env, processes, 256 * 1024, 250L)
    }

    @Test
    fun workspaceHasAppletLinksToBusybox() {
        for (applet in listOf("sh", "ls", "cat", "grep", "find", "sed", "awk", "tar", "gzip", "ps", "sleep")) {
            assertTrue("missing applet link: $applet", env.hasAppletLink(applet))
        }
        assertTrue(File(env.binDir, "sh").exists())
    }

    @Test
    fun busyboxListShowsRequiredApplets() {
        val r = executor.execute(listOf("--list"))
        assertTrue(r.stderr, r.success)
        val applets = r.stdout.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
        val required = listOf(
            "sh", "ls", "cp", "mv", "rm", "mkdir", "rmdir", "cat", "grep", "sed", "awk", "find", "xargs",
            "tar", "gzip", "head", "tail", "sort", "uniq", "wc", "chmod", "date", "env", "printf", "pwd",
            "readlink", "ln", "touch", "du", "df", "ps",
        )
        for (applet in required) assertTrue("busybox --list misses $applet", applet in applets)
        // The core is small on purpose: only the requested applets plus ash/sleep.
        assertTrue("unexpected applets: $applets", applets.size <= 35)
    }

    @Test
    fun shellCommandsFromTheRequirements() {
        val ls = executor.execute(listOf("ls", "-la"), workspace.path)
        assertTrue(ls.stderr, ls.success)
        assertTrue(ls.stdout, ls.stdout.lines().size >= 2 && ls.stdout.contains(" .bin"))

        val pwd = executor.execute(listOf("pwd"), workspace.path)
        assertEquals(workspace.path, pwd.stdout.trim())

        assertEquals("Ahura", executor.executeShell("echo Ahura").stdout.trim())

        val mk = executor.executeShell("mkdir test && cd test && touch file.txt && pwd")
        assertEquals(File(workspace, "test").path, mk.stdout.trim())
        assertTrue(File(workspace, "test/file.txt").isFile)

        val echo = executor.executeShell("echo Hello > file.txt && cat file.txt", File(workspace, "test").path)
        assertEquals(0, echo.exitCode)
        assertEquals("Hello", echo.stdout.trim())

        val find = executor.executeShell("find . -type f", File(workspace, "test").path)
        assertEquals("./file.txt", find.stdout.trim())
    }

    @Test
    fun stdoutAndStderrAreSeparate() {
        val r = executor.executeShell("echo out; echo err >&2; exit 3")
        assertEquals("out", r.stdout.trim())
        assertEquals("err", r.stderr.trim())
        assertEquals(3, r.exitCode)
        assertFalse(r.success)
        assertTrue(r.duration >= 0)
    }

    @Test
    fun environmentIsCleanAndExtrasWin() {
        val r = executor.execute(listOf("sh", "-c", "echo \$AHURA_WORKSPACE; echo \$EXTRA; echo \${ANDROID_DATA:-none}"), workspace.path, mapOf("EXTRA" to "value"))
        val lines = r.stdout.trim().split("\n")
        assertEquals(workspace.path, lines[0])
        assertEquals("value", lines[1])
        assertEquals("none", lines[2])
    }

    @Test
    fun workingDirectoryOutsideWorkspaceIsRejected() {
        val r = executor.executeShell("pwd", "/")
        assertEquals(BusyBoxExecutor.NOT_RUN_EXIT_CODE, r.exitCode)
        assertFalse(r.success)
        assertTrue(r.stderr.contains("workspace"))
        // Symlink escape is also rejected.
        val link = File(workspace, "escape")
        java.nio.file.Files.createSymbolicLink(link.toPath(), File("/").toPath())
        val viaLink = executor.executeShell("pwd", link.path)
        assertEquals(BusyBoxExecutor.NOT_RUN_EXIT_CODE, viaLink.exitCode)
        assertTrue(viaLink.stderr.contains("workspace"))
        assertTrue(processes.active().isEmpty())
    }

    @Test
    fun unknownAppletFailsWith127() {
        val r = executor.executeShell("nosuchapplet_ahura")
        assertEquals(127, r.exitCode)
        assertFalse(r.success)
        assertTrue(r.stderr.contains("not found"))
    }

    @Test
    fun streamingDeliversOutputBeforeFinish() {
        val events = Collections.synchronizedList(ArrayList<String>())
        val handle = executor.executeShellStreaming("echo one; echo two >&2; echo three", workspace.path, 0L, object : ExecutionListener {
            override fun onStart(processId: Int) {
                events.add("start:$processId")
                assertTrue(processId > 0)
            }

            override fun onOutput(processId: Int, stream: StreamKind, text: String) {
                events.add(stream.name + ":" + text.trim())
            }

            override fun onFinish(processId: Int, result: ExecutionResult) {
                events.add("finish:${result.exitCode}")
            }
        })
        val result = handle.await()
        assertTrue(result.success)
        assertTrue(events.first().startsWith("start:"))
        assertEquals("finish:0", events.last())
        val stdoutText = events.filter { it.startsWith("STDOUT:") }.joinToString("") { it.removePrefix("STDOUT:") }.trim()
        val stderrText = events.filter { it.startsWith("STDERR:") }.joinToString("") { it.removePrefix("STDERR:") }.trim()
        assertEquals("one\nthree", stdoutText)
        assertEquals("two", stderrText)
        assertEquals("one\nthree", result.stdout.trim())
        assertEquals("two", result.stderr.trim())
    }

    @Test
    fun cancelStopsProcessGroupAndBackgroundChildren() {
        val handle = executor.executeShellStreaming("sleep 30 & echo $! > bg.pid; wait", workspace.path, 0L, null)
        // Wait until the background child pid has been written.
        val pidFile = File(workspace, "bg.pid")
        var backgroundPid = -1
        for (i in 0 until 50) {
            backgroundPid = pidFile.takeIf { it.isFile }?.readText()?.trim()?.toIntOrNull() ?: -1
            if (backgroundPid > 0) break
            Thread.sleep(50)
        }
        assertTrue("background pid was not written", backgroundPid > 0)
        assertTrue(processes.isRunning(handle.processId))
        assertTrue(processes.cancel(handle.processId))
        val r = handle.await()
        assertTrue(handle.cancelled)
        assertFalse(r.success)
        assertTrue("took ${r.duration} ms", r.duration < 5000)
        assertTrue(processes.active().isEmpty())
        // The background child must be gone too: the whole process group was killed.
        var gone = false
        for (i in 0 until 40) {
            if (processGone(backgroundPid)) {
                gone = true
                break
            }
            Thread.sleep(50)
        }
        assertTrue("background child $backgroundPid survived cancel", gone)
    }

    @Test
    fun cancelUnknownProcessReturnsFalse() {
        assertFalse(processes.cancel(987654))
        executor.cancel(987654) // must not throw
    }

    @Test
    fun timeoutKillsCommandAndReports124() {
        val handle = executor.executeShellStreaming("sleep 30", workspace.path, 400L, null)
        val r = handle.await()
        assertTrue(handle.timedOut)
        assertEquals(BusyBoxExecutor.TIMEOUT_EXIT_CODE, r.exitCode)
        assertFalse(r.success)
        assertTrue("took ${r.duration} ms", r.duration in 400..4000)
        assertTrue(processes.active().isEmpty())
    }

    @Test
    fun concurrentCommandsRunInParallel() {
        val started = System.nanoTime()
        val handles = (1..3).map { n -> executor.executeShellStreaming("sleep 1; echo job$n", workspace.path, 0L, null) }
        assertEquals(3, processes.activeCount())
        val results = handles.map { it.await() }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        results.forEachIndexed { i, r -> assertEquals("job${i + 1}", r.stdout.trim()) }
        assertTrue("3 x sleep 1 took ${elapsedMs}ms", elapsedMs < 2500)
        assertTrue(processes.active().isEmpty())
    }

    @Test
    fun concurrencyLimitIsEnforced() {
        val limited = BusyBoxExecutor(env, ProcessManager(1), 64 * 1024, 200L)
        val first = limited.executeShellStreaming("sleep 2", workspace.path, 0L, null)
        val rejected = limited.executeShell("echo should-not-run", workspace.path)
        first.cancel()
        first.await()
        assertEquals(BusyBoxExecutor.NOT_RUN_EXIT_CODE, rejected.exitCode)
        assertTrue(rejected.stderr.contains("too many concurrent"))
        assertTrue(limited.processManager.active().isEmpty())
    }

    @Test
    fun outputIsTruncatedWithMarkerAndUtf8Safe() {
        val small = BusyBoxExecutor(env, ProcessManager(2), 32, 200L)
        val r = small.executeShell("printf '0123456789012345678901234567890123456789'")
        assertTrue(r.success)
        assertTrue(r.stdout.endsWith(BusyBoxExecutor.TRUNCATION_MARKER))
        val data = r.stdout.removeSuffix(BusyBoxExecutor.TRUNCATION_MARKER)
        assertEquals(32, data.toByteArray(Charsets.UTF_8).size)

        assertEquals("a", BusyBoxExecutor.takeUtf8Bytes("aé", 1))
        assertEquals("aé", BusyBoxExecutor.takeUtf8Bytes("aé", 3))
        assertEquals("a", BusyBoxExecutor.takeUtf8Bytes("aé", 2))
        assertEquals("", BusyBoxExecutor.takeUtf8Bytes("é", 1))
    }

    /** True when the process does not exist or is only a zombie waiting to be reaped by its parent. */
    private fun processGone(pid: Int): Boolean {
        val stat = File("/proc/$pid/stat")
        if (!stat.exists()) return true
        val text = try {
            stat.readText()
        } catch (e: Exception) {
            return true
        }
        val afterName = text.substringAfterLast(')').trim()
        return afterName.startsWith("Z")
    }

    @Test
    fun emptyCommandIsAnError() {
        val r = executor.execute(emptyList())
        assertEquals(BusyBoxExecutor.NOT_RUN_EXIT_CODE, r.exitCode)
        assertFalse(r.success)
        assertNotNull(r.stderr)
    }

    @Test
    fun selfTestPassesOnHost() {
        val results = RuntimeSelfTest(executor, processes, workspace).run()
        val rendered = RuntimeSelfTest.render(results)
        assertTrue(rendered, results.all { it.passed })
        assertTrue(results.size >= 14)
        assertTrue(processes.active().isEmpty())
    }
}
