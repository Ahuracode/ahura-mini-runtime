package com.ahura.miniruntime.executor

/**
 * Thin JNI binding to `libahura_proc.so` (native/src/ahura_proc.c).
 *
 * The native helper is the only place that calls fork/exec. It starts every command
 * in a new session and process group so that cancel/timeout can stop the whole tree.
 *
 * On Android the library is loaded from the APK's native library directory by the
 * normal `System.loadLibrary` mechanism. Host JVM tests set the system property
 * `ahura.native.library` to a host-built copy of the same C file.
 */
internal object NativeProcess {
    const val SIGKILL = 9
    const val SIGTERM = 15

    private val loadError: Throwable? = try {
        val custom = System.getProperty("ahura.native.library")
        if (!custom.isNullOrEmpty()) {
            System.load(custom)
        } else {
            System.loadLibrary("ahura_proc")
        }
        null
    } catch (t: Throwable) {
        t
    }

    /** True when the native helper is loaded and commands can be started. */
    val isAvailable: Boolean get() = loadError == null

    fun loadFailure(): Throwable? = loadError

    /**
     * Start [executablePath] with [argv] (argv[0] is the name the child sees) and [envp]
     * ("K=V" entries) in [cwd]. Returns [pid: Int, stdout: FileDescriptor, stderr: FileDescriptor].
     */
    @JvmStatic
    external fun spawn(executablePath: String, argv: Array<String>, envp: Array<String>, cwd: String): Array<Any>

    /** Block until the direct child exits. Returns exit code 0..255, 128+signal, or -errno. */
    @JvmStatic
    external fun waitFor(pid: Int): Int

    /** Send [signal] to the process group [pid]. Returns 0 or -errno. */
    @JvmStatic
    external fun killGroup(pid: Int, signal: Int): Int
}
