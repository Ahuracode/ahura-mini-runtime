package com.ahura.miniruntime.executor

import java.io.File

/** A command that needs an explicit "yes" from the user before it runs. */
data class ConfirmationRequest(
    val command: String,
    val workingDirectory: String,
    val reasons: List<String>,
)

/** The UI (or any host) implements this to ask the user. It is called on a worker thread and may block. */
fun interface ConfirmationHandler {
    fun confirm(request: ConfirmationRequest): Boolean
}

data class PolicyVerdict(val requiresConfirmation: Boolean, val reasons: List<String>) {
    val allowed: Boolean get() = !requiresConfirmation

    companion object {
        val ALLOW = PolicyVerdict(false, emptyList())
    }
}

/**
 * Finds commands that touch data outside the workspace, delete recursively, or affect
 * processes and disks. Such commands need user confirmation when they go through
 * [GuardedRuntimeExecutor].
 *
 * LIMIT: this is a text check, not a sandbox. The shell runs with the app's own UID, so
 * world-readable system files can still be read by a deliberately obfuscated command,
 * and nothing here can stop that. It does keep normal agent commands inside the
 * workspace and makes unusual ones visible to the user. See docs/LIMITATIONS.md.
 */
class CommandPolicy(private val workspaceDir: File) {

    fun assess(commandText: String, workingDirectory: File): PolicyVerdict {
        val tokens = tokenize(commandText)
        val reasons = LinkedHashSet<String>()
        val root = normalize(workspaceDir.absoluteFile)
        val cwd = normalize(workingDirectory.absoluteFile)

        for ((index, rawToken) in tokens.withIndex()) {
            val token = rawToken
            assessPath(token, root, cwd, reasons)
        }
        assessDestructive(tokens, reasons)
        if (FUNCTION_DEF.containsMatchIn(commandText)) {
            reasons.add("defines a shell function")
        }
        return if (reasons.isEmpty()) PolicyVerdict.ALLOW else PolicyVerdict(true, reasons.toList())
    }

    fun assessArgv(command: List<String>, workingDirectory: File): PolicyVerdict =
        assess(command.joinToString(" ") { if (it.any { c -> c.isWhitespace() }) "'" + it.replace("'", "") + "'" else it }, workingDirectory)

    private fun assessPath(token: String, root: String, cwd: String, reasons: MutableSet<String>) {
        if (token.isEmpty() || token.startsWith("-") || token.contains('=') && !token.contains('/')) return
        // Parent traversal in any position is always worth a question.
        if (token == ".." || token.startsWith("../") || token.endsWith("/..") || token.contains("/../")) {
            reasons.add("uses parent-directory traversal (..)")
            return
        }
        when {
            token == "~" || token.startsWith("~/") -> reasons.add("uses the home shorthand (~): outside the workspace")
            token.startsWith("\$HOME") || token.startsWith("\${HOME}") -> {
                val rest = token.removePrefix("\${HOME}").removePrefix("\$HOME")
                if (rest.startsWith("/") && rest.contains("..")) reasons.add("uses parent-directory traversal (..)")
            }
            token.startsWith("/") -> {
                val normalized = normalize(File(token))
                val allowedDevice = token == "/dev/null"
                if (!allowedDevice && normalized != root && !normalized.startsWith("$root/")) {
                    reasons.add("uses a path outside the workspace: $token")
                }
            }
            WINDOWS_ABS.containsMatchIn(token) -> reasons.add("uses a path outside the workspace: $token")
        }
        if (token == ".bin" || token.startsWith(".bin/") || token.contains("/.bin/") || token.endsWith("/.bin")) {
            reasons.add("touches the runtime-managed .bin directory")
        }
    }

    private fun assessDestructive(tokens: List<String>, reasons: MutableSet<String>) {
        for ((index, token) in tokens.withIndex()) {
            // The shell strips backslashes before exec (`\rm` runs `rm`, and so does `r\m`), so
            // compare the effective name with escapes removed to avoid a trivial bypass.
            val name = unescapedName(token)
            when (name) {
                "rm" -> {
                    val args = argumentsOf(tokens, index)
                    val flags = args.filter { it.startsWith("-") && !it.startsWith("--") }
                    val recursive = flags.any { it.contains('r') || it.contains('R') }
                    val force = flags.any { it.contains('f') }
                    val wildcard = args.any { it.contains('*') || it.contains('?') || it.contains('[') }
                    if (recursive && force) reasons.add("rm with recursive and force flags (-rf)")
                    else if (recursive) reasons.add("rm with recursive flag")
                    else if (force) reasons.add("rm with force flag (-f)")
                    if (wildcard) reasons.add("rm with a wildcard pattern")
                }
                "chmod" -> if (argumentsOf(tokens, index).any { it == "-R" || it.contains('R') && it.startsWith("-") }) {
                    reasons.add("chmod with recursive flag (-R)")
                }
                "find" -> {
                    val args = argumentsOf(tokens, index)
                    if (args.any { it == "-delete" }) reasons.add("find with -delete")
                    if (args.any { it == "-exec" || it == "-execdir" || it == "-ok" }) reasons.add("find with -exec")
                }
                "xargs" -> if (argumentsOf(tokens, index).any { unescapedName(it) == "rm" }) {
                    reasons.add("xargs rm")
                }
                "kill", "killall", "pkill", "reboot", "poweroff", "halt" -> reasons.add("uses $name, which affects processes or the device")
                "dd", "mkfs", "mkswap", "fdisk", "mount", "umount" -> reasons.add("uses $name, which can change disks or mounts")
            }
        }
    }

    /** Tokens after the command at [index] up to the next shell separator. */
    private fun argumentsOf(tokens: List<String>, index: Int): List<String> {
        val out = ArrayList<String>()
        for (i in index + 1 until tokens.size) {
            val t = tokens[i]
            if (t == ";" || t == "|" || t == "&&" || t == "||" || t == "&") break
            out.add(t)
        }
        return out
    }

    /** Effective command name as the shell sees it: after the last '/', with backslash escapes removed. */
    private fun unescapedName(token: String): String = token.substringAfterLast('/').replace("\\", "")

    private fun normalize(file: File): String {
        val path = file.toPath().normalize().toString()
        return if (path.length > 1 && path.endsWith("/")) path.dropLast(1) else path
    }

    private fun tokenize(text: String): List<String> {
        // Split on whitespace, quotes and shell metacharacters. Parentheses, redirects and
        // command separators are kept as tokens so argument lists can stop at them.
        val spaced = text.replace("&&", " && ").replace("||", " || ").replace(">>", " >> ").replace("<<", " << ")
        return spaced
            .replace("\"", " ")
            .replace("'", " ")
            .replace(";", " ; ")
            .replace("|", " | ")
            .replace("&", " & ")
            .replace("(", " ( ")
            .replace(")", " ) ")
            .replace("<", " < ")
            .replace(">", " > ")
            .split(Regex("\\s+"))
            .filter { it.isNotEmpty() }
    }

    companion object {
        private val WINDOWS_ABS = Regex("^[A-Za-z]:[\\\\/]")
        private val FUNCTION_DEF = Regex("[A-Za-z_:][A-Za-z0-9_:]*\\s*\\(\\)\\s*\\{")
    }
}
