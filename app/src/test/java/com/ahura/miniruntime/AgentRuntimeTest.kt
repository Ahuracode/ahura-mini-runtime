package com.ahura.miniruntime

import com.ahura.miniruntime.agent.AgentRuntime
import com.ahura.miniruntime.agent.Workspace
import com.ahura.miniruntime.executor.BusyBoxExecutor
import com.ahura.miniruntime.executor.CommandLogger
import com.ahura.miniruntime.executor.CommandPolicy
import com.ahura.miniruntime.executor.GuardedRuntimeExecutor
import com.ahura.miniruntime.executor.ProcessManager
import com.ahura.miniruntime.executor.RuntimeLimits
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AgentRuntimeTest {

    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var workspace: File
    private lateinit var agent: AgentRuntime
    private lateinit var guarded: GuardedRuntimeExecutor

    @Before
    fun setUp() {
        workspace = temp.newFolder("workspace").canonicalFile
        val raw = BusyBoxExecutor(HostFixture.environment(workspace), ProcessManager(4), 256 * 1024, 200L)
        val limits = RuntimeLimits(defaultTimeoutMs = 10_000, maxTimeoutMs = 30_000, killGraceMs = 200)
        guarded = GuardedRuntimeExecutor(
            raw,
            limits,
            CommandPolicy(workspace),
            workspace,
            CommandLogger(File(workspace, ".ahura/logs/commands.log")),
            null,
            "agent",
        )
        agent = AgentRuntime(guarded, Workspace(workspace))
    }

    @Test
    fun toolsFollowPiNaming() {
        val names = agent.tools.map { it.name }
        assertEquals(listOf("bash", "read", "write", "edit", "ls", "grep", "find"), names)
        assertTrue(agent.tools.all { it.description.isNotBlank() && it.inputSchema["type"] == "object" })
        assertTrue(agent.systemPrompt.contains("BusyBox"))
        assertTrue(agent.systemPrompt.contains(workspace.path))
    }

    @Test
    fun writeReadEditThroughTools() {
        val wrote = agent.callTool("write", mapOf("path" to "src/hello.txt", "content" to "Hello Ahura\nSecond line\n"))
        assertFalse(wrote.isError)
        assertEquals("Successfully wrote to src/hello.txt", wrote.text)

        val read = agent.callTool("read", mapOf("path" to "src/hello.txt"))
        assertFalse(read.isError)
        assertEquals("Hello Ahura\nSecond line", read.text)

        val readSome = agent.callTool("read", mapOf("path" to "src/hello.txt", "offset" to 2, "limit" to 1))
        assertEquals("Second line", readSome.text)

        val edited = agent.callTool(
            "edit",
            mapOf(
                "path" to "src/hello.txt",
                "edits" to listOf(mapOf("oldText" to "Second line", "newText" to "Changed")),
            ),
        )
        assertFalse(edited.isError)
        assertEquals("Successfully replaced 1 block(s) in src/hello.txt.", edited.text)
        assertEquals("Hello Ahura\nChanged\n", File(workspace, "src/hello.txt").readText())
    }

    @Test
    fun fileToolsRefusePathsOutsideWorkspace() {
        val outside = temp.newFile("outside.txt").apply { writeText("secret") }
        val read = agent.callTool("read", mapOf("path" to outside.path))
        assertTrue(read.isError)
        assertTrue(read.text, read.text.contains("outside the workspace"))
        val write = agent.callTool("write", mapOf("path" to "../escape.txt", "content" to "x"))
        assertTrue(write.isError)
        assertFalse(File(workspace.parentFile, "escape.txt").exists())
        val edit = agent.callTool("edit", mapOf("path" to outside.path, "edits" to listOf(mapOf("oldText" to "secret", "newText" to "x"))))
        assertTrue(edit.isError)
        assertEquals("secret", outside.readText())
    }

    @Test
    fun bashToolReturnsPiStyleResult() {
        val ok = agent.callTool("bash", mapOf("command" to "echo Ahura; pwd"))
        assertFalse(ok.text, ok.isError)
        assertTrue(ok.text.startsWith("Ahura\n${workspace.path}"))
        assertEquals(0, ok.details["exit_code"])
        assertFalse(ok.details["truncated"] as Boolean)

        val failed = agent.callTool("bash", mapOf("command" to "echo oops >&2; exit 3"))
        assertTrue(failed.isError)
        assertTrue(failed.text, failed.text.contains("oops"))
        assertTrue(failed.text.endsWith("Command exited with code 3"))
        assertEquals(3, failed.details["exit_code"])

        val empty = agent.callTool("bash", mapOf("command" to "true"))
        assertEquals("(no output)", empty.text)
    }

    @Test
    fun bashToolTruncatesAndSavesFullOutput() {
        val small = AgentRuntime(guarded, Workspace(workspace), maxToolOutputLines = 3, maxToolOutputBytes = 100)
        val r = small.callTool("bash", mapOf("command" to "printf '1\\n2\\n3\\n4\\n5\\n'"))
        assertFalse(r.text, r.isError)
        assertTrue(r.text, r.text.contains("Showing lines 3-5 of 5"))
        assertEquals(true, r.details["truncated"])
        val fullPath = r.details["full_output_path"] as String
        assertNotNull(fullPath)
        val saved = File(fullPath)
        assertTrue(saved.isFile)
        assertEquals("1\n2\n3\n4\n5\n", saved.readText().trimEnd('\n').plus("\n"))
        assertTrue(saved.absolutePath.startsWith(workspace.path))
    }

    @Test
    fun bashToolTimeoutIsAnError() {
        val r = agent.callTool("bash", mapOf("command" to "sleep 5", "timeout" to 0.3))
        assertTrue(r.isError)
        assertEquals(124, r.details["exit_code"])
        assertTrue(r.text, r.text.endsWith("Command exited with code 124"))

        val bad = agent.callTool("bash", mapOf("command" to "echo x", "timeout" to -1))
        assertTrue(bad.isError)
        assertTrue(bad.text, bad.text.contains("Invalid timeout"))
    }

    @Test
    fun bashToolRefusesDestructiveCommandsWithoutConfirmation() {
        File(workspace, "keep").mkdirs()
        val r = agent.callTool("bash", mapOf("command" to "rm -rf keep"))
        assertTrue(r.isError)
        assertTrue(r.text, r.text.contains("confirmation"))
        assertTrue(File(workspace, "keep").isDirectory)
    }

    @Test
    fun lsGrepFindTools() {
        File(workspace, "dir/sub").mkdirs()
        File(workspace, "dir/a.txt").writeText("hello needle\nsecond\n")
        File(workspace, "dir/b.log").writeText("nothing\nNEEDLE upper\n")
        File(workspace, "top.txt").writeText("needle at top\n")

        val lsRoot = agent.callTool("ls")
        assertFalse(lsRoot.isError)
        assertTrue(lsRoot.text, lsRoot.text.lines().contains("dir/") && lsRoot.text.lines().contains("top.txt"))
        val ls = agent.callTool("ls", mapOf("path" to "dir"))
        assertFalse(ls.isError)
        assertEquals("a.txt\nb.log\nsub/", ls.text)

        val grep = agent.callTool("grep", mapOf("pattern" to "needle"))
        assertFalse(grep.text, grep.isError)
        assertTrue(grep.text, grep.text.contains("dir/a.txt:1:hello needle"))
        assertTrue(grep.text, grep.text.contains("top.txt:1:needle at top"))
        assertFalse(grep.text, grep.text.contains("NEEDLE"))

        val grepI = agent.callTool("grep", mapOf("pattern" to "needle", "ignoreCase" to true, "path" to "dir"))
        assertTrue(grepI.text, grepI.text.contains("dir/b.log:2:NEEDLE upper"))

        val grepLiteral = agent.callTool("grep", mapOf("pattern" to "needle.", "literal" to true))
        assertFalse(grepLiteral.isError)
        assertEquals("(no matches)", grepLiteral.text)

        val grepNone = agent.callTool("grep", mapOf("pattern" to "zzz_not_there"))
        assertFalse(grepNone.isError)
        assertEquals("(no matches)", grepNone.text)

        val find = agent.callTool("find", mapOf("pattern" to "*.txt"))
        assertFalse(find.text, find.isError)
        assertEquals("dir/a.txt\ntop.txt", find.text)

        val findDir = agent.callTool("find", mapOf("pattern" to "*.txt", "path" to "dir"))
        assertEquals("dir/a.txt", findDir.text)

        val findOutside = agent.callTool("find", mapOf("pattern" to "*.txt", "path" to "/etc"))
        assertTrue(findOutside.isError)
    }

    @Test
    fun unknownToolAndBadArgumentsReturnErrors() {
        val unknown = agent.callTool("nope")
        assertTrue(unknown.isError)
        assertTrue(unknown.text.contains("unknown tool"))
        val bad = agent.callTool("write", mapOf("path" to "x.txt"))
        assertTrue(bad.isError)
        assertTrue(bad.text, bad.text.contains("content must be a string"))
        val badEdit = agent.callTool("edit", mapOf("path" to "x.txt", "edits" to "nope"))
        assertTrue(badEdit.isError)
    }

    @Test
    fun agentCommandsAreLoggedWithAgentSource() {
        agent.callTool("bash", mapOf("command" to "echo logged-by-agent"))
        val log = File(workspace, ".ahura/logs/commands.log").readText()
        assertTrue(log.contains("\"source\":\"agent\""))
        assertTrue(log.contains("\"command\":\"echo logged-by-agent\""))
    }
}
