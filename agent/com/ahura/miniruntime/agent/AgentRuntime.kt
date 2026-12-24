package com.ahura.miniruntime.agent

import com.ahura.miniruntime.executor.ExecutionListener
import com.ahura.miniruntime.executor.RuntimeExecutor
import com.ahura.miniruntime.executor.StreamKind
import java.io.File
import java.io.IOException
import java.util.UUID

/** Result of a tool call, in the shape a Pi tool returns to the model. */
data class ToolOutcome(
    val text: String,
    val isError: Boolean = false,
    /** Structured values for programmatic callers (Pi: `details` / `structuredContent`). */
    val details: Map<String, Any?> = emptyMap(),
)

/**
 * One agent tool: name, description, JSON-schema-like input description and handler.
 * The names and argument shapes follow Pi's built-in tools (bash, read, write, edit,
 * plus ls, grep, find), so a Pi host can register them as custom tools without changes.
 */
class ToolSpec(
    val name: String,
    val label: String,
    val description: String,
    val inputSchema: Map<String, Any?>,
    private val handler: (Map<String, Any?>) -> ToolOutcome,
) {
    fun call(arguments: Map<String, Any?>): ToolOutcome = try {
        handler(arguments)
    } catch (e: SecurityException) {
        ToolOutcome("Error: ${e.message}", isError = true)
    } catch (e: IOException) {
        ToolOutcome("Error: ${e.message}", isError = true)
    } catch (e: IllegalArgumentException) {
        ToolOutcome("Error: ${e.message}", isError = true)
    } catch (e: Exception) {
        ToolOutcome("Error: ${e.javaClass.simpleName}: ${e.message}", isError = true)
    }
}

data class BashToolResult(
    val text: String,
    val output: String,
    val truncated: Boolean,
    val fullOutputPath: String?,
    val exitCode: Int,
    val wallTimeSeconds: Double,
    val success: Boolean,
) {
    fun toDetails(): Map<String, Any?> = buildMap {
        put("output", output)
        put("truncated", truncated)
        if (fullOutputPath != null) put("full_output_path", fullOutputPath)
        put("exit_code", exitCode)
        put("wall_time_seconds", wallTimeSeconds)
    }
}

/**
 * The agent-facing API of Ahura Mini Runtime.
 *
 * It executes commands through [RuntimeExecutor] (no terminal UI) and gives the agent
 * workspace-confined file tools. Every command and every file path goes through the
 * workspace boundary; the shell is also checked by the guarded executor's policy.
 *
 * Typical use:
 *
 *     val runtime = AhuraRuntime.executorForAgent()
 *     val result = runtime.executeShell(script = "ls -la && pwd", workingDirectory = workspace, timeout = 10000)
 *     println(result.stdout)
 *
 *     val agent = AhuraRuntime.agent()
 *     val bash = agent.tools.first { it.name == "bash" }
 *     println(bash.call(mapOf("command" to "echo Ahura")).text)
 */
class AgentRuntime(
    val executor: RuntimeExecutor,
    val workspace: Workspace,
    private val toolOutputDir: File = File(workspace.canonicalRoot, ".ahura/tool-output"),
    private val maxToolOutputLines: Int = Workspace.DEFAULT_MAX_LINES,
    private val maxToolOutputBytes: Int = Workspace.DEFAULT_MAX_BYTES,
) : AgentHost {

    override val workspaceRoot: File get() = workspace.canonicalRoot

    override val tools: List<ToolSpec> by lazy { buildTools() }

    override val systemPrompt: String by lazy { buildSystemPrompt() }

    /** Call a tool by name with decoded arguments. Unknown tools return an error outcome. */
    fun callTool(name: String, arguments: Map<String, Any?> = emptyMap()): ToolOutcome =
        tools.firstOrNull { it.name == name }?.call(arguments)
            ?: ToolOutcome("Error: unknown tool: $name", isError = true)

    // ---------- bash ----------

    /**
     * Run [command] with BusyBox ash in the workspace and return Pi's bash-tool result:
     * combined output truncated to the last 2000 lines / 50 KB, exit code and wall time.
     * A non-zero exit code is an error result for the model.
     */
    fun bash(command: String, timeoutSeconds: Double? = null): BashToolResult {
        val timeoutMs = resolveTimeoutMs(timeoutSeconds)
        val combined = StringBuilder()
        val lock = Any()
        val handle = executor.executeShellStreaming(
            command,
            workspaceRoot.path,
            timeoutMs,
            object : ExecutionListener {
                override fun onOutput(processId: Int, stream: StreamKind, text: String) {
                    synchronized(lock) { combined.append(text) }
                }
            },
        )
        val started = System.nanoTime()
        val result = handle.await()
        val wallSeconds = (System.nanoTime() - started) / 1_000_000_000.0
        val raw = synchronized(lock) { combined.toString() }.ifEmpty { result.stdout + result.stderr }
        val trunc = truncateTail(raw, maxToolOutputLines, maxToolOutputBytes)

        var fullPath: String? = null
        if (trunc.truncated) {
            try {
                toolOutputDir.mkdirs()
                val file = File(toolOutputDir, "bash-${System.currentTimeMillis()}-${UUID.randomUUID().toString().take(8)}.log")
                file.writeText(raw, Charsets.UTF_8)
                fullPath = file.absolutePath
            } catch (_: IOException) {
                fullPath = null
            }
        }

        var text = trunc.text.ifEmpty { "(no output)" }
        if (trunc.truncated) {
            val firstShown = trunc.totalLines - trunc.shownLines + 1
            val where = if (fullPath != null) "Full output: $fullPath" else "Full output could not be saved."
            text += if (trunc.partialFirstLine) {
                "\n\n[Showing the last ${formatSize(trunc.shownBytes)} of line ${trunc.totalLines}. $where]"
            } else {
                "\n\n[Showing lines $firstShown-${trunc.totalLines} of ${trunc.totalLines}. $where]"
            }
        }
        if (result.exitCode != 0) {
            text += "\n\nCommand exited with code ${result.exitCode}"
        }
        return BashToolResult(
            text = text,
            output = trunc.text,
            truncated = trunc.truncated,
            fullOutputPath = fullPath,
            exitCode = result.exitCode,
            wallTimeSeconds = wallSeconds,
            success = result.exitCode == 0,
        )
    }

    // ---------- tool wiring ----------

    private fun buildTools(): List<ToolSpec> = listOf(
        ToolSpec(
            name = "bash",
            label = "bash",
            description = "Execute a shell command with BusyBox ash in the workspace. " +
                "Output (stdout and stderr) is truncated to the last $maxToolOutputLines lines or ${maxToolOutputBytes / 1024}KB. " +
                "Available applets: sh, ls, cp, mv, rm, mkdir, rmdir, cat, grep, sed, awk, find, xargs, tar, gzip, head, tail, " +
                "sort, uniq, wc, chmod, date, env, printf, pwd, readlink, ln, touch, du, df, ps, sleep. No Node, Python or Git.",
            inputSchema = schema(
                mapOf(
                    "command" to mapOf("type" to "string", "description" to "Shell command to execute"),
                    "timeout" to mapOf("type" to "number", "description" to "Timeout in seconds (optional)"),
                ),
                required = listOf("command"),
            ),
        ) { args ->
            val command = args.reqString("command")
            val timeout = args.optionalDouble("timeout")
            val r = bash(command, timeout)
            ToolOutcome(r.text, isError = !r.success, details = r.toDetails())
        },
        ToolSpec(
            name = "read",
            label = "read",
            description = "Read a UTF-8 text file inside the workspace. Output is truncated to $maxToolOutputLines lines " +
                "or ${maxToolOutputBytes / 1024}KB (whichever is hit first). Use offset/limit for large files.",
            inputSchema = schema(
                mapOf(
                    "path" to mapOf("type" to "string", "description" to "Path to the file to read (relative to the workspace, or absolute inside it)"),
                    "offset" to mapOf("type" to "number", "description" to "Line number to start reading from (1-indexed)"),
                    "limit" to mapOf("type" to "number", "description" to "Maximum number of lines to read"),
                ),
                required = listOf("path"),
            ),
        ) { args ->
            val offset = args.optionalInt("offset")
            val limit = args.optionalInt("limit")
            val r = workspace.read(args.reqString("path"), offset, limit)
            var text = r.text
            val next = r.nextOffset
            if (r.resumeByte != null) {
                // A single line was cut by the byte cap. There is no next line to start from,
                // so tell the agent how to read the remainder from the raw byte offset.
                text += "\n\n[Line ${r.startLine} was cut at ${maxToolOutputBytes / 1024}KB. " +
                    "Its remainder starts at byte ${r.resumeByte}; read it with the bash tool:\n" +
                    "  dd if='$path' bs=1 skip=${r.resumeByte} status=none\n]"
            }
            when {
                next != null && limit != null -> {
                    text += "\n\n[${r.totalLines - r.endLine} more lines in file. Use offset=$next to continue.]"
                }
                next != null -> {
                    text += "\n\n[Showing lines ${r.startLine}-${r.endLine} of ${r.totalLines} (${maxToolOutputLines} lines or ${maxToolOutputBytes / 1024}KB limit). Use offset=$next to continue.]"
                }
            }
            ToolOutcome(text, details = mapOf("startLine" to r.startLine, "endLine" to r.endLine, "totalLines" to r.totalLines, "truncated" to r.truncated))
        },
        ToolSpec(
            name = "write",
            label = "write",
            description = "Write content to a file inside the workspace. Creates the file and missing parent directories, and replaces the file if it exists.",
            inputSchema = schema(
                mapOf(
                    "path" to mapOf("type" to "string", "description" to "Path to the file to write (relative to the workspace)"),
                    "content" to mapOf("type" to "string", "description" to "Content to write to the file"),
                ),
                required = listOf("path", "content"),
            ),
        ) { args ->
            val path = args.reqString("path")
            workspace.write(path, args.reqString("content", allowEmpty = true))
            ToolOutcome("Successfully wrote to $path")
        },
        ToolSpec(
            name = "edit",
            label = "edit",
            description = "Edit a file inside the workspace with exact-text replacements. Each oldText must occur exactly once in the file at the time of its edit.",
            inputSchema = schema(
                mapOf(
                    "path" to mapOf("type" to "string", "description" to "Path to the file to edit (relative to the workspace)"),
                    "edits" to mapOf(
                        "type" to "array",
                        "description" to "Edits to apply in order",
                        "items" to mapOf(
                            "type" to "object",
                            "properties" to mapOf(
                                "oldText" to mapOf("type" to "string", "description" to "Exact text to replace (must be unique)"),
                                "newText" to mapOf("type" to "string", "description" to "Replacement text"),
                            ),
                            "required" to listOf("oldText", "newText"),
                        ),
                    ),
                ),
                required = listOf("path", "edits"),
            ),
        ) { args ->
            val path = args.reqString("path")
            val rawEdits = args["edits"] as? List<*> ?: throw IllegalArgumentException("edits must be an array")
            val edits = rawEdits.mapIndexed { index, item ->
                val map = item as? Map<*, *> ?: throw IllegalArgumentException("edit ${index + 1} must be an object")
                EditOp(
                    oldText = map["oldText"] as? String ?: throw IllegalArgumentException("edit ${index + 1}: oldText must be a string"),
                    newText = map["newText"] as? String ?: throw IllegalArgumentException("edit ${index + 1}: newText must be a string"),
                )
            }
            ToolOutcome(workspace.edit(path, edits))
        },
        ToolSpec(
            name = "ls",
            label = "ls",
            description = "List a directory inside the workspace. Entries are sorted by name; directories end with '/'.",
            inputSchema = schema(
                mapOf(
                    "path" to mapOf("type" to "string", "description" to "Directory to list (default: workspace root)"),
                    "limit" to mapOf("type" to "number", "description" to "Maximum number of entries to return (default: 500)"),
                ),
            ),
        ) { args ->
            val limit = args.optionalInt("limit") ?: 500
            val entries = workspace.list(args.optionalString("path"), limit)
            ToolOutcome(if (entries.isEmpty()) "(empty directory)" else entries.joinToString("\n"))
        },
        ToolSpec(
            name = "grep",
            label = "grep",
            description = "Search file contents in the workspace with BusyBox grep. Returns matching lines with file paths and line numbers.",
            inputSchema = schema(
                mapOf(
                    "pattern" to mapOf("type" to "string", "description" to "Search pattern (basic regular expression, or literal text when literal=true)"),
                    "path" to mapOf("type" to "string", "description" to "Directory or file to search (default: workspace root)"),
                    "ignoreCase" to mapOf("type" to "boolean", "description" to "Case-insensitive search (default: false)"),
                    "literal" to mapOf("type" to "boolean", "description" to "Treat pattern as literal text (default: false)"),
                    "context" to mapOf("type" to "number", "description" to "Lines of context before and after a match (default: 0)"),
                    "limit" to mapOf("type" to "number", "description" to "Maximum number of output lines (default: 100)"),
                ),
                required = listOf("pattern"),
            ),
        ) { args ->
            val pattern = args.reqString("pattern")
            val limit = (args.optionalInt("limit") ?: 100).coerceAtLeast(1)
            val target = workspace.resolve(args.optionalString("path") ?: ".", true)
            val argv = ArrayList<String>()
            argv += "grep"
            argv += "-r"
            argv += "-n"
            if (args.optionalBoolean("ignoreCase") == true) argv += "-i"
            if (args.optionalBoolean("literal") == true) argv += "-F"
            val context = args.optionalInt("context") ?: 0
            if (context > 0) {
                argv += "-C"
                argv += context.toString()
            }
            argv += "-e"
            argv += pattern
            argv += workspace.relative(target)
            val result = executor.execute(argv, workspaceRoot.path, null, 0L)
            if (result.exitCode == 1 && result.stdout.isEmpty()) {
                ToolOutcome("(no matches)")
            } else if (result.exitCode != 0 && result.stdout.isEmpty()) {
                ToolOutcome("Error: grep failed: ${result.stderr.trim()}", isError = true)
            } else {
                val lines = result.stdout.trimEnd('\n').split("\n").map { it.removePrefix("./") }
                val shown = lines.take(limit)
                var text = shown.joinToString("\n")
                if (lines.size > shown.size) text += "\n\n[${lines.size - shown.size} more matching lines not shown]"
                ToolOutcome(text)
            }
        },
        ToolSpec(
            name = "find",
            label = "find",
            description = "Find files in the workspace by file-name glob pattern (for example *.txt). Returns paths relative to the search directory.",
            inputSchema = schema(
                mapOf(
                    "pattern" to mapOf("type" to "string", "description" to "File-name glob pattern, e.g. *.txt"),
                    "path" to mapOf("type" to "string", "description" to "Directory to search in (default: workspace root)"),
                    "limit" to mapOf("type" to "number", "description" to "Maximum number of results (default: 1000)"),
                ),
                required = listOf("pattern"),
            ),
        ) { args ->
            val pattern = args.reqString("pattern")
            if (pattern.contains('/')) throw IllegalArgumentException("find pattern matches file names and must not contain '/'")
            val limit = (args.optionalInt("limit") ?: 1000).coerceAtLeast(1)
            val target = workspace.resolve(args.optionalString("path") ?: ".", true)
            val result = executor.execute(
                listOf("find", workspace.relative(target), "-type", "f", "-name", pattern),
                workspaceRoot.path,
                null,
                0L,
            )
            if (result.exitCode != 0) {
                ToolOutcome("Error: find failed: ${result.stderr.trim()}", isError = true)
            } else {
                val lines = result.stdout.split("\n").filter { it.isNotEmpty() }.map { it.removePrefix("./") }
                val shown = lines.take(limit)
                var text = shown.joinToString("\n")
                if (lines.size > shown.size) text += "\n\n[${lines.size - shown.size} more results not shown]"
                ToolOutcome(text.ifEmpty { "(no files found)" })
            }
        },
    )

    private fun buildSystemPrompt(): String = """
        You are running inside Ahura Mini Runtime on Android. Commands run directly on the Android kernel
        through BusyBox ash, in a minimal Linux userspace. There is no root, no full Linux distribution,
        no Node.js, no Python and no Git.

        Workspace: ${workspaceRoot.path} (this is HOME and the current directory).
        Available applets: sh, ls, cp, mv, rm, mkdir, rmdir, cat, grep, sed, awk, find, xargs, tar, gzip,
        head, tail, sort, uniq, wc, chmod, date, env, printf, pwd, readlink, ln, touch, du, df, ps, sleep.
        Scripts with a "#!/bin/sh" line will not start directly; run them as: sh script.sh
        Keep paths relative to the workspace. Paths outside the workspace need the user's confirmation.
        Output is truncated (last $maxToolOutputLines lines or ${maxToolOutputBytes / 1024}KB); read or grep files for
        more context. Commands have a timeout; long work should be split into smaller steps.
    """.trimIndent()

    // ---------- helpers ----------

    private data class TailTruncation(
        val text: String,
        val truncated: Boolean,
        val totalLines: Int,
        val shownLines: Int,
        val shownBytes: Int,
        val partialFirstLine: Boolean,
    )

    private fun truncateTail(content: String, maxLines: Int, maxBytes: Int): TailTruncation {
        val lines = if (content.isEmpty()) listOf("") else content.removeSuffix("\n").split("\n")
        val total = lines.size
        var bytes = 0
        var start = total
        while (start > 0) {
            if (total - start + 1 > maxLines) break
            val line = lines[start - 1]
            val add = line.toByteArray(Charsets.UTF_8).size + (if (start < total) 1 else 0)
            if (bytes + add > maxBytes) {
                if (start == total) {
                    val partial = Workspace.takeUtf8Bytes(line, maxBytes)
                    return TailTruncation(partial, true, total, 1, partial.toByteArray(Charsets.UTF_8).size, true)
                }
                break
            }
            bytes += add
            start--
        }
        val text = lines.subList(start, total).joinToString("\n")
        return TailTruncation(text, start > 0, total, total - start, bytes, false)
    }

    private fun resolveTimeoutMs(timeoutSeconds: Double?): Long {
        if (timeoutSeconds == null) return 0L
        if (!timeoutSeconds.isFinite() || timeoutSeconds <= 0.0) {
            throw IllegalArgumentException("Invalid timeout: must be a finite number of seconds")
        }
        return (timeoutSeconds * 1000.0).toLong().coerceAtLeast(1L)
    }

    private fun formatSize(bytes: Int): String = when {
        bytes >= 1024 * 1024 -> String.format("%.1fMB", bytes / (1024.0 * 1024.0))
        bytes >= 1024 -> "${bytes / 1024}KB"
        else -> "${bytes}B"
    }

    private fun schema(properties: Map<String, Any?>, required: List<String> = emptyList()): Map<String, Any?> = mapOf(
        "type" to "object",
        "properties" to properties,
        "required" to required,
    )

    private fun Map<String, Any?>.reqString(key: String, allowEmpty: Boolean = false): String {
        val value = this[key] as? String ?: throw IllegalArgumentException("$key must be a string")
        if (!allowEmpty && value.isEmpty()) throw IllegalArgumentException("$key must not be empty")
        return value
    }

    private fun Map<String, Any?>.optionalString(key: String): String? = this[key] as? String

    private fun Map<String, Any?>.optionalDouble(key: String): Double? = when (val v = this[key]) {
        null -> null
        is Number -> v.toDouble()
        is String -> v.toDoubleOrNull() ?: throw IllegalArgumentException("$key must be a number")
        else -> throw IllegalArgumentException("$key must be a number")
    }

    private fun Map<String, Any?>.optionalInt(key: String): Int? = when (val v = this[key]) {
        null -> null
        is Number -> v.toInt()
        is String -> v.toIntOrNull() ?: throw IllegalArgumentException("$key must be an integer")
        else -> throw IllegalArgumentException("$key must be an integer")
    }

    private fun Map<String, Any?>.optionalBoolean(key: String): Boolean? = when (val v = this[key]) {
        null -> null
        is Boolean -> v
        else -> throw IllegalArgumentException("$key must be a boolean")
    }
}
