package com.ahura.miniruntime.executor

import java.util.concurrent.ConcurrentHashMap

/** Snapshot of one running command, for status UIs and logs. */
data class ProcessInfo(val pid: Int, val command: String, val startedAtMs: Long)

/**
 * Keeps track of the commands that are running now.
 *
 * The number of concurrent commands is limited (default 4) so that an agent cannot
 * exhaust the phone's memory or process table. Every running command registers here
 * and is removed when it finishes, so [cancelAll] and app shutdown can reach it.
 */
class ProcessManager(val maxConcurrent: Int = 4) {

    /** What the executor must implement for a running command. */
    interface ManagedProcess {
        val pid: Int
        val command: String
        val startedAtMs: Long
        fun requestCancel()
    }

    private val running = ConcurrentHashMap<Int, ManagedProcess>()
    private val registerLock = Any()

    /** Register [process]; returns false when the concurrency limit is reached. */
    fun tryRegister(process: ManagedProcess): Boolean {
        synchronized(registerLock) {
            if (running.size >= maxConcurrent) return false
            return running.putIfAbsent(process.pid, process) == null
        }
    }

    fun unregister(pid: Int) {
        running.remove(pid)
    }

    /** Cancel one running command by its process id. Returns false when it is not running. */
    fun cancel(pid: Int): Boolean {
        val process = running[pid] ?: return false
        process.requestCancel()
        return true
    }

    /** Cancel all running commands. Returns how many were asked to stop. */
    fun cancelAll(): Int {
        var count = 0
        for (process in running.values.toList()) {
            process.requestCancel()
            count++
        }
        return count
    }

    fun activeCount(): Int = running.size

    fun active(): List<ProcessInfo> =
        running.values.map { ProcessInfo(it.pid, it.command, it.startedAtMs) }.sortedBy { it.startedAtMs }

    fun isRunning(pid: Int): Boolean = running.containsKey(pid)
}
