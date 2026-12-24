package com.ahura.miniruntime

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ahura.miniruntime.agent.Workspace
import com.ahura.miniruntime.executor.BusyBoxExecutor
import com.ahura.miniruntime.executor.ConfirmationHandler
import com.ahura.miniruntime.executor.ConfirmationRequest
import com.ahura.miniruntime.executor.EnvironmentManager
import com.ahura.miniruntime.executor.ProcessManager
import com.ahura.miniruntime.executor.RuntimeSelfTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * On-device tests. Run with:
 *
 *     adb shell am instrument -w com.ahura.miniruntime.test/androidx.test.runner.AndroidJUnitRunner
 *
 * or use scripts/device-test.sh, which installs the APK first.
 */
@RunWith(AndroidJUnit4::class)
class RuntimeInstrumentedTest {

    private lateinit var context: Context
    private lateinit var manager: RuntimeManager

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        manager = RuntimeManager.get(context)
    }

    @Test
    fun runtimeIsReadyAndExecutableLivesInNativeLibraryDir() {
        assertNull("runtime init error: ${manager.initError}", manager.initError)
        val busybox = File(manager.busyboxPath)
        assertTrue("busybox missing at ${manager.busyboxPath}", busybox.isFile)
        assertTrue("busybox is empty", busybox.length() > 100_000)
        // The executable must be the APK's extracted native library, not a file in app data
        // (Android 10+ blocks executing files from writable app-home directories).
        assertTrue(manager.busyboxPath, manager.busyboxPath.startsWith(manager.nativeLibDir))
        assertFalse(manager.busyboxPath.startsWith(context.filesDir.path))
        assertTrue("applet links missing", manager.appletLinksReady)
        assertTrue(manager.environment.hasAppletLink("sh"))
        assertTrue(manager.environment.hasAppletLink("ls"))
        assertTrue("workspace missing", manager.workspace.isDirectory)
        assertTrue(File(manager.workspace, "AGENTS.md").isFile)
        // No INTERNET permission: the core works offline and makes no network calls.
        val info = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
        val permissions = info.requestedPermissions?.toList() ?: emptyList()
        assertFalse("INTERNET permission must not be requested", permissions.contains(Manifest.permission.INTERNET))
    }

    @Test
    fun busyboxListOnDevice() {
        val r = manager.executor.execute(listOf("--list"), manager.workspace.path)
        assertTrue(r.stderr, r.success)
        val applets = r.stdout.lines().map { it.trim() }.filter { it.isNotEmpty() }
        for (applet in listOf("sh", "ls", "cp", "mv", "rm", "mkdir", "rmdir", "cat", "grep", "sed", "awk", "find", "xargs", "tar", "gzip", "head", "tail", "sort", "uniq", "wc", "chmod", "date", "env", "printf", "pwd", "readlink", "ln", "touch", "du", "df", "ps", "sleep")) {
            assertTrue("busybox --list misses $applet: $applets", applet in applets)
        }
        assertTrue("too many applets: $applets", applets.size <= 35)
    }

    @Test
    fun requiredShellChecksOnDevice() {
        val root = manager.workspace.canonicalPath
        val run = "device-${System.currentTimeMillis()}"

        val ls = manager.executor.execute(listOf("ls", "-la"), root)
        assertTrue(ls.stderr, ls.success && ls.stdout.lines().size >= 2)

        assertEquals(root, manager.executor.execute(listOf("pwd"), root).stdout.trim())
        assertEquals("Ahura", manager.executor.executeShell("echo Ahura", root).stdout.trim())

        val mk = manager.executor.executeShell("mkdir $run && cd $run && touch file.txt && pwd", root)
        assertEquals(File(root, run).path, mk.stdout.trim())
        assertTrue(File(root, "$run/file.txt").isFile)

        val echo = manager.executor.executeShell("echo Hello > file.txt && cat file.txt", File(root, run).path)
        assertEquals("Hello", echo.stdout.trim())

        val find = manager.executor.executeShell("find . -type f", File(root, run).path)
        assertEquals("./file.txt", find.stdout.trim())

        // Error handling
        val bad = manager.executor.executeShell("true; exit 9", root)
        assertEquals(9, bad.exitCode)
        assertFalse(bad.success)
        val unknown = manager.executor.executeShell("nosuchapplet_ahura", root)
        assertEquals(127, unknown.exitCode)
        assertTrue(unknown.stderr.contains("not found"))

        // Workspace boundary
        val outside = manager.executor.executeShell("pwd", "/")
        assertEquals(BusyBoxExecutor.NOT_RUN_EXIT_CODE, outside.exitCode)
        assertTrue(outside.stderr.contains("workspace"))

        manager.executor.execute(listOf("rm", "-r", run), root)
    }

    @Test
    fun selfTestPassesOnDevice() {
        val results = RuntimeSelfTest(manager.executor, manager.processManager, manager.workspace).run()
        val rendered = RuntimeSelfTest.render(results)
        assertTrue(rendered, results.all { it.passed })
        assertTrue(rendered, results.size >= 14)
        assertTrue(manager.processManager.active().isEmpty())
    }

    @Test
    fun workspaceStateSurvivesNewExecutorLikeAfterAppRestart() {
        // A fresh EnvironmentManager + BusyBoxExecutor simulates a new process after app restart:
        // nothing is kept in memory, only the workspace on disk and the APK's native library.
        val env2 = EnvironmentManager(manager.nativeLibDir, manager.busyboxPath, manager.workspace)
        env2.prepareWorkspace(manager.coreApplets)
        val exec2 = BusyBoxExecutor(env2, ProcessManager(4), manager.limits.maxOutputBytes, manager.limits.killGraceMs)
        val name = "restart-${System.currentTimeMillis()}.txt"
        assertTrue(manager.executor.executeShell("mkdir -p persist && echo saved > persist/$name", manager.workspace.path).success)
        val r = exec2.executeShell("cat persist/$name", manager.workspace.path)
        assertTrue(r.stderr, r.success)
        assertEquals("saved", r.stdout.trim())
        exec2.execute(listOf("rm", "-r", "persist"), manager.workspace.path)
    }

    @Test
    fun agentToolsWorkOnDevice() {
        val agent = manager.agent
        assertEquals(listOf("bash", "read", "write", "edit", "ls", "grep", "find"), agent.tools.map { it.name })
        val file = "agent-${System.currentTimeMillis()}.txt"
        assertFalse(agent.callTool("write", mapOf("path" to file, "content" to "alpha\nbeta\n")).isError)
        assertEquals("alpha\nbeta", agent.callTool("read", mapOf("path" to file)).text)
        assertFalse(agent.callTool("edit", mapOf("path" to file, "edits" to listOf(mapOf("oldText" to "beta", "newText" to "gamma")))).isError)
        assertEquals("alpha\ngamma", agent.callTool("read", mapOf("path" to file)).text)

        val bash = agent.callTool("bash", mapOf("command" to "echo Ahura; pwd"))
        assertFalse(bash.text, bash.isError)
        assertTrue(bash.text, bash.text.startsWith("Ahura\n${manager.workspace.canonicalPath}"))
        assertEquals(0, bash.details["exit_code"])

        val grep = agent.callTool("grep", mapOf("pattern" to "gamma"))
        assertFalse(grep.text, grep.isError)
        assertTrue(grep.text, grep.text.contains("$file:2:gamma"))

        val find = agent.callTool("find", mapOf("pattern" to file))
        assertEquals(file, find.text)

        val escape = agent.callTool("read", mapOf("path" to "/etc/hosts"))
        assertTrue(escape.isError)
        assertTrue(escape.text, escape.text.contains("outside the workspace"))

        // The call is in the command log with source "agent".
        val log = File(manager.workspace, ".ahura/logs/commands.log")
        assertTrue(log.isFile)
        assertTrue(log.readText().contains("\"source\":\"agent\""))

        manager.executor.execute(listOf("rm", file), manager.workspace.path)
    }

    @Test
    fun destructiveCommandNeedsUserConfirmation() {
        val previous = manager.confirmationHandler
        try {
            val dir = File(manager.workspace, "confirm-${System.currentTimeMillis()}").apply { mkdirs() }
            var seen: ConfirmationRequest? = null
            manager.confirmationHandler = ConfirmationHandler { request ->
                seen = request
                false
            }
            val denied = manager.uiExecutor.executeShell("rm -rf ${dir.name}", manager.workspace.path, 5000L)
            assertEquals(BusyBoxExecutor.NOT_RUN_EXIT_CODE, denied.exitCode)
            assertTrue(denied.stderr, denied.stderr.contains("confirmation"))
            assertNotNull("confirmation handler was not asked", seen)
            assertTrue(seen!!.reasons.any { it.contains("rm") })
            assertTrue("directory was deleted without confirmation", dir.isDirectory)

            manager.confirmationHandler = ConfirmationHandler { request -> request.command.contains(dir.name) }
            val approved = manager.uiExecutor.executeShell("rm -rf ${dir.name}", manager.workspace.path, 5000L)
            assertEquals(approved.stderr, 0, approved.exitCode)
            assertFalse(dir.exists())
        } finally {
            manager.confirmationHandler = previous
        }
    }

    @Test
    fun workManagerJobRunsInBackground() {
        val name = "wm-${System.currentTimeMillis()}.txt"
        val id = RuntimeJobWorker.enqueue(context, "echo workmanager > $name", 5000L, "instrumented-${System.currentTimeMillis()}")
        val result = File(manager.workspace, ".ahura/jobs/work-$id.txt")
        val deadline = System.currentTimeMillis() + 30_000
        while (!result.exists() && System.currentTimeMillis() < deadline) Thread.sleep(200)
        assumeTrue("WorkManager did not run the job within 30 s on this device", result.exists())
        assertTrue(result.readText(), result.readText().contains("exit: 0"))
        val check = manager.executor.executeShell("cat $name", manager.workspace.path)
        assertEquals("workmanager", check.stdout.trim())
        manager.executor.execute(listOf("rm", name), manager.workspace.path)
    }

    @Test
    fun modulesAreOptionalAndNotBundled() {
        val modules = manager.modules.modules()
        assertEquals(listOf("compiler", "curl", "git", "python", "sqlite"), modules.map { it.id })
        assertTrue("core must ship no optional module", modules.none { it.presentOnDevice })
    }

    /**
     * Prints real in-app numbers to logcat (tag AhuraMeasure) for scripts/measure-device.sh:
     * shell startup time through the raw executor, PSS while idle, and PSS while a command runs.
     */
    @Test
    fun measureShellStartupAndRam() {
        val raw = manager.executor
        val ws = manager.workspace.path
        // Warm-up, then measure 20 x "sh -c true".
        raw.executeShell("true", ws, 5000L)
        val runs = 20
        val started = System.nanoTime()
        repeat(runs) {
            val r = raw.executeShell("true", ws, 5000L)
            assertTrue(r.stderr, r.success)
        }
        val avgMs = (System.nanoTime() - started) / 1_000_000.0 / runs
        val idlePssKb = pssKb()
        val handle = raw.executeShellStreaming("sleep 3", ws, 10_000L, null)
        Thread.sleep(1200)
        val busyPssKb = pssKb()
        assertTrue(handle.await().success)
        android.util.Log.i(
            "AhuraMeasure",
            "shell_startup_avg_ms=%.2f idle_pss_kb=%d busy_pss_kb=%d".format(java.util.Locale.US, avgMs, idlePssKb, busyPssKb),
        )
        assertTrue(avgMs > 0.0 && idlePssKb > 0 && busyPssKb > 0)
    }

    private fun pssKb(): Int {
        val info = android.os.Debug.MemoryInfo()
        android.os.Debug.getMemoryInfo(info)
        return info.totalPss
    }

    @Test
    fun workspaceRejectsEscapePaths() {
        val ws = Workspace(manager.workspace)
        try {
            ws.resolve("../../etc/hosts", false)
            throw AssertionError("escape was not rejected")
        } catch (e: SecurityException) {
            assertTrue(e.message!!.contains("outside the workspace"))
        }
    }
}
