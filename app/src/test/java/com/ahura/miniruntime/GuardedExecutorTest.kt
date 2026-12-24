package com.ahura.miniruntime

import com.ahura.miniruntime.executor.BusyBoxExecutor
import com.ahura.miniruntime.executor.CommandLogger
import com.ahura.miniruntime.executor.CommandPolicy
import com.ahura.miniruntime.executor.ConfirmationHandler
import com.ahura.miniruntime.executor.ConfirmationRequest
import com.ahura.miniruntime.executor.GuardedRuntimeExecutor
import com.ahura.miniruntime.executor.ProcessManager
import com.ahura.miniruntime.executor.RuntimeLimits
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicReference

class GuardedExecutorTest {

    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var workspace: File
    private lateinit var raw: BusyBoxExecutor
    private lateinit var logger: CommandLogger

    @Before
    fun setUp() {
        workspace = temp.newFolder("workspace").canonicalFile
        raw = BusyBoxExecutor(HostFixture.environment(workspace), ProcessManager(4), 256 * 1024, 200L)
        logger = CommandLogger(File(workspace, ".ahura/logs/commands.log"))
    }

    private fun guarded(
        limits: RuntimeLimits = RuntimeLimits(),
        confirm: ConfirmationHandler? = null,
    ): GuardedRuntimeExecutor = GuardedRuntimeExecutor(raw, limits, CommandPolicy(workspace), workspace, logger, confirm, "test")

    @Test
    fun defaultTimeoutIsApplied() {
        val limits = RuntimeLimits(defaultTimeoutMs = 300, maxTimeoutMs = 2000, killGraceMs = 150)
        val r = guarded(limits).executeShell("sleep 5")
        assertEquals(BusyBoxExecutor.TIMEOUT_EXIT_CODE, r.exitCode)
        assertFalse(r.success)
        assertTrue("took ${r.duration} ms", r.duration < 3000)
    }

    @Test
    fun timeoutIsCappedAtMax() {
        val limits = RuntimeLimits(defaultTimeoutMs = 300, maxTimeoutMs = 400, killGraceMs = 150)
        val r = guarded(limits).executeShell("sleep 5", workspace.path, 999_999L)
        assertEquals(BusyBoxExecutor.TIMEOUT_EXIT_CODE, r.exitCode)
        assertTrue(r.duration < 3000)
    }

    @Test
    fun destructiveCommandIsRefusedWithoutHandler() {
        val dir = File(workspace, "keep")
        dir.mkdirs()
        val r = guarded().executeShell("rm -rf keep")
        assertEquals(BusyBoxExecutor.NOT_RUN_EXIT_CODE, r.exitCode)
        assertFalse(r.success)
        assertTrue(r.stderr, r.stderr.contains("confirmation"))
        assertTrue(dir.isDirectory)
    }

    @Test
    fun destructiveCommandNeedsApprovalAndRunsWhenApproved() {
        val dir = File(workspace, "build")
        dir.mkdirs()
        File(dir, "a.txt").writeText("x")
        val seen = AtomicReference<ConfirmationRequest>()
        val r = guarded(confirm = ConfirmationHandler { request ->
            seen.set(request)
            true
        }).executeShell("rm -rf build")
        assertEquals(r.stderr, 0, r.exitCode)
        assertTrue(r.success)
        assertFalse(dir.exists())
        assertTrue(seen.get().reasons.any { it.contains("rm") })
    }

    @Test
    fun destructiveCommandDoesNotRunWhenDenied() {
        val dir = File(workspace, "build")
        dir.mkdirs()
        File(dir, "a.txt").writeText("x")
        val r = guarded(confirm = ConfirmationHandler { false }).executeShell("rm -rf build")
        assertEquals(BusyBoxExecutor.NOT_RUN_EXIT_CODE, r.exitCode)
        assertTrue(File(dir, "a.txt").isFile)
    }

    @Test
    fun outsidePathNeedsConfirmation() {
        val r = guarded().executeShell("cat /etc/hostname")
        assertEquals(BusyBoxExecutor.NOT_RUN_EXIT_CODE, r.exitCode)
        assertTrue(r.stderr.contains("outside the workspace"))
    }

    @Test
    fun oversizedScriptIsRefused() {
        val limits = RuntimeLimits(maxScriptBytes = 32)
        val r = guarded(limits).executeShell("echo " + "a".repeat(100))
        assertEquals(BusyBoxExecutor.NOT_RUN_EXIT_CODE, r.exitCode)
        assertTrue(r.stderr.contains("too long"))
    }

    @Test
    fun streamingIsGuardedToo() {
        val r = guarded().executeShellStreaming("rm -rf keep", workspace.path, 0L, null).await()
        assertEquals(BusyBoxExecutor.NOT_RUN_EXIT_CODE, r.exitCode)
        val ok = guarded(confirm = ConfirmationHandler { true }).executeShellStreaming("echo streamed", workspace.path, 0L, null)
        assertEquals("streamed", ok.await().stdout.trim())
    }

    @Test
    fun everyCommandIsLogged() {
        val executor = guarded()
        executor.executeShell("echo logged")
        executor.executeShell("rm -rf keep")
        val lines = File(workspace, ".ahura/logs/commands.log").readLines()
        assertEquals(2, lines.size)
        assertTrue(lines[0].contains("\"command\":\"echo logged\""))
        assertTrue(lines[0].contains("\"exit\":0"))
        assertTrue(lines[0].contains("\"source\":\"test\""))
        assertTrue(lines[0].contains("\"confirmed\":true"))
        assertTrue(lines[1].contains("\"exit\":126"))
        assertTrue(lines[1].contains("\"confirmed\":false"))
    }

    @Test
    fun cancelReachesTheDelegate() {
        val handle = guarded().executeShellStreaming("sleep 20", workspace.path, 0L, null)
        Thread.sleep(250)
        guarded().cancel(handle.processId)
        val r = handle.await()
        assertFalse(r.success)
        assertTrue(handle.cancelled)
    }
}
