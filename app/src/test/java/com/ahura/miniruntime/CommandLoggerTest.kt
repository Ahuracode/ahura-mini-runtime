package com.ahura.miniruntime

import com.ahura.miniruntime.executor.CommandLogger
import com.ahura.miniruntime.executor.CommandRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CommandLoggerTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun record(command: String, exit: Int = 0) = CommandRecord(
        timestampMs = 1700000000000L,
        source = "test",
        command = command,
        workingDirectory = "/data/data/com.ahura.miniruntime/files/workspace",
        exitCode = exit,
        durationMs = 12,
        timedOut = false,
        cancelled = false,
        stdoutBytes = 5,
        stderrBytes = 0,
        truncated = false,
        confirmed = true,
    )

    @Test
    fun writesOneJsonObjectPerLine() {
        val file = File(temp.root, "logs/commands.log")
        val logger = CommandLogger(file)
        logger.log(record("echo \"hi\"\nnext"))
        logger.log(record("exit 3", 3))
        val lines = file.readLines()
        assertEquals(2, lines.size)
        assertTrue(lines[0].startsWith("{\"ts\":1700000000000,\"source\":\"test\","))
        assertTrue(lines[0].contains("\"command\":\"echo \\\"hi\\\"\\nnext\""))
        assertTrue(lines[0].contains("\"exit\":0"))
        assertTrue(lines[1].contains("\"exit\":3"))
        assertFalse(lines[0].contains("\n"))
    }

    @Test
    fun escapesControlCharactersAndUnicodeLineSeparators() {
        assertEquals("a\\\"b\\\\c\\n\\t\\u0001", CommandLogger.escape("a\"b\\c\n\t\u0001"))
        assertEquals("a\\u2028b", CommandLogger.escape("a\u2028b"))
    }

    @Test
    fun rotatesWhenFileIsFull() {
        val file = File(temp.root, "commands.log")
        val logger = CommandLogger(file, maxBytes = 400)
        repeat(6) { logger.log(record("echo line $it")) }
        val backup = File(file.path + ".1")
        assertTrue("backup should exist", backup.isFile)
        assertTrue(file.length() <= 520)
        assertTrue(backup.readText().contains("\"command\""))
    }

    @Test
    fun longCommandsAreCapped() {
        val line = CommandLogger.toJsonLine(record("x".repeat(10_000)))
        assertTrue(line.length < 5000)
    }
}
