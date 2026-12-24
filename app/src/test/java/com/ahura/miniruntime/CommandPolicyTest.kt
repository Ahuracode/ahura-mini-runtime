package com.ahura.miniruntime

import com.ahura.miniruntime.executor.CommandPolicy
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CommandPolicyTest {

    @get:Rule
    val temp = TemporaryFolder()

    private var counter = 0

    private fun policy(): Pair<CommandPolicy, File> {
        val workspace = temp.newFolder("ws-${counter++}").canonicalFile
        return CommandPolicy(workspace) to workspace
    }

    private fun needsConfirm(command: String): Boolean {
        val (p, ws) = policy()
        return p.assess(command, ws).requiresConfirmation
    }

    @Test
    fun normalWorkspaceCommandsAreAllowed() {
        val allowed = listOf(
            "ls -la",
            "pwd",
            "echo Ahura",
            "echo Hello > file.txt && cat file.txt",
            "mkdir -p src/main && cd src/main && touch a.txt",
            "grep -rn needle .",
            "sed -i 's/a/b/' file.txt",
            "awk '{print \$1}' file.txt | sort | uniq -c",
            "find . -type f -name '*.txt'",
            "rm file.txt",
            "cp a.txt b.txt",
            "echo x 2>/dev/null",
            "cat \$HOME/file.txt",
            "cd sub && ls",
        )
        for (command in allowed) assertFalse("should be allowed: $command", needsConfirm(command))
    }

    @Test
    fun outsideWorkspacePathsNeedConfirmation() {
        val commands = listOf(
            "cat /etc/hosts",
            "cd / && ls",
            "echo x > /sdcard/out.txt",
            "ls ..",
            "cat ../secret.txt",
            "ls ~/",
            "ls \$HOME/../other",
            "cat \$HOME",
        )
        for (command in commands) {
            if (command == "cat \$HOME") {
                assertFalse("workspace home is inside the workspace: $command", needsConfirm(command))
            } else {
                assertTrue("should need confirmation: $command", needsConfirm(command))
            }
        }
    }

    @Test
    fun absoluteWorkspacePathIsAllowed() {
        val (p, ws) = policy()
        assertFalse(p.assess("cat ${ws.path}/file.txt", ws).requiresConfirmation)
        assertTrue(p.assess("cat ${ws.path}/../escape.txt", ws).requiresConfirmation)
    }

    @Test
    fun destructiveCommandsNeedConfirmation() {
        val commands = listOf(
            "rm -rf build",
            "rm -fr build",
            "rm -r dir",
            "rm -f file.txt",
            "rm *.txt",
            "chmod -R 777 .",
            "find . -name '*.tmp' -delete",
            "find . -type f -exec cat {} \\;",
            "echo a | xargs rm",
            "kill 1",
            "true; rm -rf /",
            "x() { x | x; }; x",
            "mv .bin/sh x",
        )
        for (command in commands) assertTrue("should need confirmation: $command", needsConfirm(command))
    }

    @Test
    fun reasonsAreReported() {
        val (p, ws) = policy()
        val verdict = p.assess("rm -rf /", ws)
        assertTrue(verdict.requiresConfirmation)
        assertTrue(verdict.reasons.any { it.contains("outside the workspace") })
        assertTrue(verdict.reasons.any { it.contains("rm") })
    }

    @Test
    fun assessArgvQuotesArgumentsWithSpaces() {
        val (p, ws) = policy()
        assertFalse(p.assessArgv(listOf("echo", "hello world"), ws).requiresConfirmation)
        assertTrue(p.assessArgv(listOf("cat", "/etc/passwd"), ws).requiresConfirmation)
        assertTrue(p.assessArgv(listOf("rm", "-rf", "build"), ws).requiresConfirmation)
    }
}
