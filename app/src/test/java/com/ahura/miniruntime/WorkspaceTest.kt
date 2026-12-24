package com.ahura.miniruntime

import com.ahura.miniruntime.agent.EditOp
import com.ahura.miniruntime.agent.Workspace
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files

class WorkspaceTest {

    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var root: File
    private lateinit var ws: Workspace

    @Before
    fun setUp() {
        root = temp.newFolder("workspace").canonicalFile
        ws = Workspace(root)
    }

    @Test
    fun writeReadList() {
        ws.write("notes/hello.txt", "line1\nline2\nline3\n")
        assertTrue(File(root, "notes/hello.txt").isFile)
        val r = ws.read("notes/hello.txt")
        // The read tool returns lines without the file's final newline.
        assertEquals("line1\nline2\nline3", r.text)
        assertEquals("line1\nline2\nline3\n", File(root, "notes/hello.txt").readText())
        assertEquals(1, r.startLine)
        assertEquals(3, r.totalLines)
        assertEquals(listOf("notes/"), ws.list(null))
        assertEquals(listOf("hello.txt"), ws.list("notes"))
    }

    @Test
    fun readOffsetAndLimit() {
        ws.write("f.txt", (1..10).joinToString("\n") { "line$it" })
        val r = ws.read("f.txt", offset = 3, limit = 4)
        assertEquals("line3\nline4\nline5\nline6", r.text)
        assertEquals(3, r.startLine)
        assertEquals(6, r.endLine)
        assertTrue(r.truncated)
        assertEquals(7, r.nextOffset)
        val last = ws.read("f.txt", offset = 9)
        assertEquals("line9\nline10", last.text)
        assertFalse(last.truncated)
        assertEquals(null, last.nextOffset)
    }

    @Test
    fun readEnforcesMaxLinesAndBytes() {
        ws.write("big.txt", (1..100).joinToString("\n") { "line$it" })
        val linesLimited = ws.read("big.txt", maxLines = 5)
        assertEquals(5, linesLimited.endLine)
        assertTrue(linesLimited.truncated)
        assertEquals(6, linesLimited.nextOffset)

        ws.write("long.txt", "a".repeat(100) + "\n" + "b".repeat(10))
        val bytesLimited = ws.read("long.txt", maxBytes = 50)
        assertEquals(1, bytesLimited.endLine)
        assertEquals("a".repeat(50), bytesLimited.text)
        assertTrue(bytesLimited.truncated)
        assertEquals(2, bytesLimited.nextOffset)

        ws.write("single.txt", "b".repeat(20))
        val single = ws.read("single.txt", maxBytes = 5)
        assertEquals("bbbbb", single.text)
        assertTrue(single.truncated)
    }

    @Test
    fun readRejectsMissingBinaryAndBadOffsets() {
        assertThrows(IOException::class.java) { ws.read("missing.txt") }
        ws.write("bin.dat", "abc\u0000def")
        assertThrows(IOException::class.java) { ws.read("bin.dat") }
        ws.write("small.txt", "a\nb")
        assertThrows(IllegalArgumentException::class.java) { ws.read("small.txt", offset = 0) }
        assertThrows(IllegalArgumentException::class.java) { ws.read("small.txt", offset = 5) }
        assertThrows(IllegalArgumentException::class.java) { ws.read("small.txt", limit = 0) }
    }

    @Test
    fun editReplacesExactlyOncePerBlock() {
        ws.write("code.txt", "alpha\nbeta\ngamma\nbeta\n")
        val msg = ws.edit("code.txt", listOf(EditOp("alpha", "ALPHA"), EditOp("gamma\n", "GAMMA\n")))
        assertTrue(msg.startsWith("Successfully replaced 2 block(s)"))
        assertEquals("ALPHA\nbeta\nGAMMA\nbeta", ws.read("code.txt").text)
        assertEquals("ALPHA\nbeta\nGAMMA\nbeta\n", File(root, "code.txt").readText())
    }

    @Test
    fun editFailsWithoutWritingWhenOldTextIsMissingOrAmbiguous() {
        ws.write("code.txt", "beta\nbeta\n")
        assertThrows(IllegalArgumentException::class.java) { ws.edit("code.txt", listOf(EditOp("beta", "x"))) }
        assertEquals("beta\nbeta", ws.read("code.txt").text)
        assertThrows(IllegalArgumentException::class.java) { ws.edit("code.txt", listOf(EditOp("missing", "x"))) }
        assertThrows(IllegalArgumentException::class.java) { ws.edit("code.txt", listOf(EditOp("", "x"))) }
        assertThrows(IllegalArgumentException::class.java) { ws.edit("code.txt", emptyList()) }
        assertEquals("beta\nbeta\n", File(root, "code.txt").readText())
    }

    @Test
    fun pathsOutsideWorkspaceAreRejected() {
        val outside = temp.newFile("outside.txt").apply { writeText("secret") }.canonicalFile
        assertThrows(SecurityException::class.java) { ws.read(outside.path) }
        assertThrows(SecurityException::class.java) { ws.write(outside.path, "x") }
        assertThrows(SecurityException::class.java) { ws.write("../escape.txt", "x") }
        assertThrows(SecurityException::class.java) { ws.read("sub/../../escape.txt") }
        assertFalse(File(root.parentFile, "escape.txt").exists())

        // Symlink inside the workspace that points outside must not be followed.
        val link = File(root, "link")
        Files.createSymbolicLink(link.toPath(), temp.root.toPath())
        assertThrows(SecurityException::class.java) { ws.read("link/outside.txt") }
        assertThrows(SecurityException::class.java) { ws.write("link/new.txt", "x") }
        assertThrows(SecurityException::class.java) { ws.list("link") }
    }

    @Test
    fun absoluteWorkspacePathIsAccepted() {
        ws.write("abs.txt", "ok")
        assertEquals("ok", ws.read(File(root, "abs.txt").path).text)
        assertEquals("abs.txt", ws.relative(File(root, "abs.txt")))
    }

    private fun assertThrows(type: Class<out Throwable>, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            if (type.isInstance(t)) return
            throw AssertionError("expected ${type.simpleName} but got ${t.javaClass.simpleName}: ${t.message}", t)
        }
        throw AssertionError("expected ${type.simpleName} but nothing was thrown")
    }
}
