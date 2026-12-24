package com.ahura.miniruntime

import android.content.Context
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.io.File
import java.util.UUID

/**
 * WorkManager worker for deferrable background commands (for example "run this later
 * when the device is idle"). WorkManager decides when to run it and survives app
 * restarts; the OS may delay or stop it, so it does not guarantee exact timing or
 * perpetual execution.
 *
 * The command runs through [RuntimeManager.serviceExecutor] with the workspace boundary
 * and policy. Destructive commands are refused because nobody can confirm them here.
 * The result is written to `workspace/.ahura/jobs/work-<id>.txt`.
 */
class RuntimeJobWorker(context: Context, params: WorkerParameters) : Worker(context, params) {

    override fun doWork(): Result {
        val script = inputData.getString(KEY_SCRIPT) ?: return Result.failure()
        val timeoutMs = inputData.getLong(KEY_TIMEOUT_MS, 0L)
        val manager = RuntimeManager.get(applicationContext)
        // The runtime may be broken on this device (e.g. missing native helper). Enqueue as a
        // retryable failure instead of running a command that can only produce a confusing error.
        if (manager.initError != null) return Result.retry()
        val result = manager.serviceExecutor.executeShell(script, manager.workspace.path, timeoutMs)
        return try {
            val dir = File(manager.workspace, ".ahura/jobs")
            dir.mkdirs()
            File(dir, "work-${id}.txt").writeText(
                "script:\n$script\n\nexit: ${result.exitCode}\nsuccess: ${result.success}\ndurationMs: ${result.duration}\n" +
                    "\n--- stdout ---\n${result.stdout}\n--- stderr ---\n${result.stderr}\n",
            )
            if (result.success) Result.success() else Result.failure()
        } catch (t: Throwable) {
            Result.failure()
        }
    }

    companion object {
        private const val KEY_SCRIPT = "script"
        private const val KEY_TIMEOUT_MS = "timeoutMs"

        /** Queue [script] as a one-time background job. Returns the WorkManager request id. */
        fun enqueue(context: Context, script: String, timeoutMs: Long = 0L, uniqueName: String = "ahura-job"): UUID {
            val request = OneTimeWorkRequestBuilder<RuntimeJobWorker>()
                .setInputData(
                    Data.Builder()
                        .putString(KEY_SCRIPT, script)
                        .putLong(KEY_TIMEOUT_MS, timeoutMs)
                        .build(),
                )
                .addTag("ahura-job")
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(uniqueName, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
            return request.id
        }
    }
}
