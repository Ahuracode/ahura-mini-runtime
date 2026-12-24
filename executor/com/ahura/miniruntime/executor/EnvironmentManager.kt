package com.ahura.miniruntime.executor

import java.io.File
import java.io.IOException
import java.nio.file.Files

/**
 * Owns the workspace layout and the environment of every command.
 *
 * Workspace layout (default `/data/data/com.ahura.miniruntime/files/workspace`):
 *
 *     .bin/     symlinks (sh, ls, cat, ...) -> nativeLibraryDir/libahura_busybox.so
 *     .tmp/     TMPDIR for commands
 *     .ahura/   runtime logs and tool output (commands.log, logs/, tool-output/)
 *
 * File operations are confined to the workspace: [resolveWorkingDirectory] rejects
 * every directory outside it, including symlink escapes.
 */
class EnvironmentManager(
    val nativeLibDir: String,
    val busyboxPath: String,
    val workspaceDir: File,
) {
    val binDir: File get() = File(workspaceDir, BIN_DIR)
    val tmpDir: File get() = File(workspaceDir, TMP_DIR)
    val ahuraDir: File get() = File(workspaceDir, AHURA_DIR)

    /**
     * Create the workspace directories and make sure every applet name in [applets]
     * is a symlink in `.bin` that points at the BusyBox native library.
     *
     * Only BusyBox itself lives in (and is executed from) the read-only native library
     * directory. The symlinks are never executed directly: the kernel follows them to
     * the native library directory, which Android 10+ allows.
     */
    @Synchronized
    fun prepareWorkspace(applets: List<String>): Int {
        workspaceDir.mkdirs()
        tmpDir.mkdirs()
        ahuraDir.mkdirs()
        binDir.mkdirs()
        var created = 0
        for (applet in applets) {
            if (ensureAppletLink(applet)) created++
        }
        return created
    }

    /** Create or repair the `.bin/<applet>` symlink. Returns true when a link now exists. */
    fun ensureAppletLink(applet: String): Boolean {
        if (!APPLET_NAME.matches(applet)) return false
        val link = File(binDir, applet)
        val target = File(busyboxPath).absoluteFile
        return try {
            if (Files.isSymbolicLink(link.toPath())) {
                val current = Files.readSymbolicLink(link.toPath()).toString()
                if (current == target.path) return true
                Files.delete(link.toPath())
            } else if (link.exists()) {
                // Never leave a real file in .bin: it could not be executed on Android 10+.
                link.delete()
            }
            binDir.mkdirs()
            Files.createSymbolicLink(link.toPath(), target.toPath())
            true
        } catch (e: IOException) {
            false
        } catch (e: UnsupportedOperationException) {
            false
        }
    }

    /** True when [applet] is a working symlink to the BusyBox native library. */
    fun hasAppletLink(applet: String): Boolean {
        val link = File(binDir, applet).toPath()
        return Files.isSymbolicLink(link) && Files.readSymbolicLink(link).toString() == File(busyboxPath).absolutePath
    }

    /**
     * Resolve the working directory for a command. `null` or blank means the workspace root.
     * Relative paths are resolved against the workspace. Anything that ends up outside the
     * workspace (absolute path, `..`, symlink) throws [IllegalArgumentException].
     */
    fun resolveWorkingDirectory(requested: String?): File {
        val root = workspaceDir.canonicalFile
        if (requested.isNullOrBlank()) return root
        val candidate = File(requested)
        val resolved = (if (candidate.isAbsolute) candidate else File(root, requested)).canonicalFile
        if (resolved != root && !resolved.path.startsWith(root.path + File.separator)) {
            throw IllegalArgumentException("working directory must stay inside the workspace: $requested")
        }
        if (!resolved.isDirectory) {
            throw IllegalArgumentException("working directory does not exist: $requested")
        }
        return resolved
    }

    /**
     * Environment for child processes. The app's own environment is NOT inherited, so no
     * Android internals leak into commands. [extra] is applied last and can override values.
     * [workingDirectory] (the resolved cwd the child will chdir into) fixes `$PWD` so programs
     * that trust `getenv("PWD")` see the real directory instead of a stale workspace root.
     *
     * @throws IllegalArgumentException for malformed names or values (contains '=' or NUL)
     */
    fun buildEnvironment(extra: Map<String, String>?, workingDirectory: String? = null): List<String> {
        val env = LinkedHashMap<String, String>()
        val root = workspaceDir.absolutePath
        env["PATH"] = binDir.absolutePath
        env["HOME"] = root
        env["PWD"] = workingDirectory ?: root
        env["TMPDIR"] = tmpDir.absolutePath
        env["SHELL"] = File(binDir, "sh").absolutePath
        env["TERM"] = "dumb"
        env["LANG"] = "C"
        env["LC_ALL"] = "C"
        env["AHURA"] = "1"
        env["AHURA_WORKSPACE"] = root
        if (extra != null) {
            for ((key, value) in extra) {
                require(key.isNotEmpty() && !key.contains('=') && !key.contains('\u0000')) { "invalid environment name: $key" }
                require(!value.contains('\u0000')) { "invalid environment value for $key" }
                env[key] = value
            }
        }
        return env.map { (k, v) -> "$k=$v" }
    }

    /** True when [file] is inside the workspace (after resolving symlinks). Missing files are checked by parent. */
    fun isInsideWorkspace(file: File): Boolean {
        val root = workspaceDir.canonicalFile
        val resolved = try {
            file.canonicalFile
        } catch (e: IOException) {
            return false
        }
        return resolved == root || resolved.path.startsWith(root.path + File.separator)
    }

    companion object {
        const val BIN_DIR = ".bin"
        const val TMP_DIR = ".tmp"
        const val AHURA_DIR = ".ahura"
        private val APPLET_NAME = Regex("[a-z][a-z0-9_]*")
    }
}
