package com.ahura.miniruntime.agent

import java.io.File
import java.io.IOException

/** Result of [Workspace.read]. Line numbers are 1-based. */
data class ReadResult(
    val text: String,
    val startLine: Int,
    val endLine: Int,
    val totalLines: Int,
    val truncated: Boolean,
    val nextOffset: Int?,
    /** Byte offset where the cut line's remainder starts (when a single line exceeded the byte cap). */
    val resumeByte: Long? = null,
)

/** One exact-text replacement for [Workspace.edit]. */
data class EditOp(val oldText: String, val newText: String)

/**
 * File operations that stay inside the agent workspace.
 *
 * Every path is resolved to its canonical form (symlinks and `..` included) and must be
 * the workspace root or below it. Paths outside the workspace, including symlinks that
 * point outside, throw [SecurityException]. This is the enforced boundary for the
 * structured file tools. The shell has a separate, text-based policy (see CommandPolicy).
 */
class Workspace(root: File) {
    val canonicalRoot: File = root.canonicalFile

    /** Resolve [path] (relative to the workspace, or absolute inside it) to a canonical file. */
    fun resolve(path: String, mustExist: Boolean): File {
        require(path.isNotEmpty() && !path.contains('\u0000')) { "invalid path" }
        val raw = File(path)
        val candidate = if (raw.isAbsolute) raw else File(canonicalRoot, path)
        val canonical = try {
            candidate.canonicalFile
        } catch (e: IOException) {
            throw IOException("invalid path: $path", e)
        }
        if (canonical != canonicalRoot && !canonical.path.startsWith(canonicalRoot.path + File.separator)) {
            throw SecurityException("path is outside the workspace: $path")
        }
        if (mustExist && !canonical.exists()) throw IOException("file not found: $path")
        return canonical
    }

    fun relative(file: File): String = file.canonicalFile.relativeTo(canonicalRoot).path.ifEmpty { "." }

    fun createDirectories(path: String): File {
        val dir = resolve(path, false)
        if (dir.exists() && !dir.isDirectory) throw IOException("not a directory: $path")
        if (!dir.exists() && !dir.mkdirs()) throw IOException("cannot create directory: $path")
        return dir
    }

    /**
     * Read a UTF-8 text file. [offset] is the first 1-based line to return, [limit] the
     * maximum number of lines. Output is capped at [maxLines] lines and [maxBytes] bytes.
     */
    fun read(
        path: String,
        offset: Int? = null,
        limit: Int? = null,
        maxLines: Int = DEFAULT_MAX_LINES,
        maxBytes: Int = DEFAULT_MAX_BYTES,
    ): ReadResult {
        val file = resolve(path, true)
        if (!file.isFile) throw IOException("not a regular file: $path")
        val content = file.readText(Charsets.UTF_8)
        if (content.contains('\u0000')) throw IOException("binary file is not supported by read: $path")
        // A single trailing newline ends the last line; it does not start an empty line.
        val lines = if (content.isEmpty()) emptyList() else content.removeSuffix("\n").split("\n")
        val total = lines.size
        if (total == 0) return ReadResult("", 1, 0, 0, false, null)
        val start = offset ?: 1
        if (start < 1) throw IllegalArgumentException("offset must be 1 or more")
        if (start > total) throw IllegalArgumentException("offset $start is beyond the end of the file ($total lines total)")
        if (limit != null && limit < 1) throw IllegalArgumentException("limit must be 1 or more")
        val wantedLines = minOf(limit ?: maxLines, maxLines)
        val wantedEnd = minOf(total, start + wantedLines - 1)

        // Take whole lines while they fit the byte limit. If the first line alone is too
        // big, return a byte-bounded prefix of that line.
        var bytes = 0
        var end = start - 1
        var partialLine: String? = null
        for (i in start..wantedEnd) {
            val line = lines[i - 1]
            val lineBytes = line.toByteArray(Charsets.UTF_8).size + (if (i > start) 1 else 0)
            if (bytes + lineBytes > maxBytes) {
                if (end < start) {
                    partialLine = takeUtf8Bytes(line, maxBytes)
                    end = start
                }
                break
            }
            bytes += lineBytes
            end = i
        }
        val body = partialLine ?: lines.subList(start - 1, end).joinToString("\n")
        val nextOffset = if (end < total) end + 1 else null
        // Byte position where the first returned line begins in the file. Needed so the rest
        // of a single line that was cut by the byte cap can still be recovered.
        val lineStartByte = (0 until start - 1).fold(0L) { acc, i -> acc + lines[i].toByteArray(Charsets.UTF_8).size + 1 }
        val resumeByte = if (partialLine != null) lineStartByte + partialLine.toByteArray(Charsets.UTF_8).size.toLong() else null
        // "truncated" means: the file has more content that this read did not return.
        val truncated = nextOffset != null || partialLine != null
        return ReadResult(body, start, end, total, truncated, nextOffset, resumeByte)
    }

    companion object {
        const val DEFAULT_MAX_LINES = 2000
        const val DEFAULT_MAX_BYTES = 50 * 1024

        /** Longest prefix of [text] whose UTF-8 form is at most [maxBytes] bytes. */
        fun takeUtf8Bytes(text: String, maxBytes: Int): String {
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

    /** Write (create or replace) a UTF-8 text file, creating parent directories inside the workspace. */
    fun write(path: String, content: String): File {
        val file = resolve(path, false)
        if (file == canonicalRoot) throw IOException("cannot write to the workspace root")
        if (file.isDirectory) throw IOException("path is a directory: $path")
        val parent = file.parentFile ?: throw IOException("invalid path: $path")
        if (!parent.exists() && !parent.mkdirs()) throw IOException("cannot create parent directory for: $path")
        val parentCanonical = parent.canonicalFile
        if (parentCanonical != canonicalRoot && !parentCanonical.path.startsWith(canonicalRoot.path + File.separator)) {
            throw SecurityException("path is outside the workspace: $path")
        }
        file.writeText(content, Charsets.UTF_8)
        return file
    }

    /**
     * Apply exact-text replacements in order. Every `oldText` must occur exactly once in
     * the current file content, otherwise nothing is written and an exception is thrown.
     */
    fun edit(path: String, edits: List<EditOp>): String {
        require(edits.isNotEmpty()) { "no edits given" }
        val file = resolve(path, true)
        if (!file.isFile) throw IOException("not a regular file: $path")
        val original = file.readText(Charsets.UTF_8)
        var updated = original
        for ((index, edit) in edits.withIndex()) {
            val n = index + 1
            if (edit.oldText.isEmpty()) throw IllegalArgumentException("edit $n: oldText is empty")
            if (edit.oldText == edit.newText) throw IllegalArgumentException("edit $n: oldText and newText are the same")
            val first = updated.indexOf(edit.oldText)
            if (first < 0) throw IllegalArgumentException("edit $n: oldText was not found in $path")
            if (updated.indexOf(edit.oldText, first + 1) >= 0) {
                throw IllegalArgumentException("edit $n: oldText occurs more than once in $path; include more context to make it unique")
            }
            updated = updated.replaceRange(first, first + edit.oldText.length, edit.newText)
        }
        if (updated != original) file.writeText(updated, Charsets.UTF_8)
        return "Successfully replaced ${edits.size} block(s) in $path."
    }

    /** Directory entries sorted by name; directories get a trailing "/". */
    fun list(path: String?, limit: Int = 500): List<String> {
        val dir = resolve(path ?: ".", true)
        if (!dir.isDirectory) throw IOException("not a directory: ${path ?: "."}")
        val children = dir.listFiles() ?: throw IOException("cannot list: ${path ?: "."}")
        return children.sortedBy { it.name }.take(limit).map { if (it.isDirectory) it.name + "/" else it.name }
    }
}
