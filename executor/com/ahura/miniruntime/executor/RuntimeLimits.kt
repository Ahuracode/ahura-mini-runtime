package com.ahura.miniruntime.executor

/**
 * Safety limits of the runtime. The defaults are small on purpose: the target device
 * has 4 GB of RAM and the runtime must stay light while idle and while a command runs.
 * `runtime/config/runtime-defaults.json` mirrors these values for the app.
 */
data class RuntimeLimits(
    /** Output kept per stream (stdout and stderr separately). More is dropped with a marker. */
    val maxOutputBytes: Int = 256 * 1024,
    /** Maximum number of commands that may run at the same time. */
    val maxConcurrent: Int = 4,
    /** Timeout used when the caller passes 0 or a negative value. */
    val defaultTimeoutMs: Long = 30_000L,
    /** Upper bound for any timeout. Longer work belongs in a foreground service task. */
    val maxTimeoutMs: Long = 10 * 60_000L,
    /** Time between SIGTERM and SIGKILL when cancelling or timing out a command. */
    val killGraceMs: Long = 300L,
    /** Maximum size of a script or command line accepted by the guarded executor. */
    val maxScriptBytes: Int = 32 * 1024,
    /** Size at which the command log is rotated (one old file is kept). */
    val logMaxBytes: Long = 256 * 1024,
)
