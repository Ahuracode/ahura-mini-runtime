package com.ahura.miniruntime.executor

import java.io.File
import java.io.IOException

/** One line of the command log. No user names, chat ids, keys or other personal data. */
data class CommandRecord(
    val timestampMs: Long,
    val source: String,
    val command: String,
    val workingDirectory: String,
    val exitCode: Int,
    val durationMs: Long,
    val timedOut: Boolean,
    val cancelled: Boolean,
    val stdoutBytes: Int,
    val stderrBytes: Int,
    val truncated: Boolean,
    val confirmed: Boolean,
)

/**
 * Appends one JSON object per command to `.ahura/logs/commands.log` in the workspace.
 * The file is rotated once it reaches [maxBytes] (one old file is kept).
 * Logging never throws: a full disk must not break command execution.
 */
class CommandLogger(private val logFile: File, private val maxBytes: Long = 256 * 1024) {

    @Synchronized
    fun log(record: CommandRecord) {
        try {
            logFile.parentFile?.mkdirs()
            if (logFile.exists() && logFile.length() + 512 > maxBytes) rotate()
            logFile.appendText(toJsonLine(record) + "\n")
        } catch (_: IOException) {
        } catch (_: SecurityException) {
        }
    }

    private fun rotate() {
        val old = File(logFile.path + ".1")
        if (old.exists()) old.delete()
        logFile.renameTo(old)
    }

    companion object {
        fun toJsonLine(record: CommandRecord): String {
            val command = if (record.command.length > MAX_COMMAND_CHARS) record.command.take(MAX_COMMAND_CHARS) + "…" else record.command
            return buildString {
                append('{')
                append("\"ts\":").append(record.timestampMs)
                append(",\"source\":\"").append(escape(record.source)).append('"')
                append(",\"cwd\":\"").append(escape(record.workingDirectory)).append('"')
                append(",\"command\":\"").append(escape(command)).append('"')
                append(",\"exit\":").append(record.exitCode)
                append(",\"durationMs\":").append(record.durationMs)
                append(",\"timedOut\":").append(record.timedOut)
                append(",\"cancelled\":").append(record.cancelled)
                append(",\"stdoutBytes\":").append(record.stdoutBytes)
                append(",\"stderrBytes\":").append(record.stderrBytes)
                append(",\"truncated\":").append(record.truncated)
                append(",\"confirmed\":").append(record.confirmed)
                append('}')
            }
        }

        /** Minimal JSON string escaping (RFC 8259). */
        fun escape(value: String): String {
            val sb = StringBuilder(value.length + 8)
            for (ch in value) {
                when (ch) {
                    '"' -> sb.append("\\\"")
                    '\\' -> sb.append("\\\\")
                    '\n' -> sb.append("\\n")
                    '\r' -> sb.append("\\r")
                    '\t' -> sb.append("\\t")
                    '\b' -> sb.append("\\b")
                    '\u000C' -> sb.append("\\f")
                    else -> if (ch < ' ' || ch == '\u2028' || ch == '\u2029') {
                        sb.append("\\u").append(String.format("%04x", ch.code))
                    } else {
                        sb.append(ch)
                    }
                }
            }
            return sb.toString()
        }

        private const val MAX_COMMAND_CHARS = 4096
    }
}
