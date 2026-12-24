package com.ahura.miniruntime

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import com.ahura.miniruntime.executor.ExecutionListener
import com.ahura.miniruntime.executor.StreamKind
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.jvm.Volatile

/**
 * Foreground service for a long-running command started from the UI.
 *
 * It shows an ongoing notification (Android requires it for foreground work) and runs the
 * command through [RuntimeManager.serviceExecutor]: destructive or out-of-workspace
 * commands are refused here because there is no dialog to ask the user.
 *
 * Android limits foreground services. On Android 14+ a dataSync service has a time limit
 * (6 hours on Android 15), and the system can stop it when resources are low. This is
 * not a promise of perpetual background execution. Results are written to
 * `workspace/.ahura/jobs/`.
 */
class RuntimeTaskService : Service() {

    private lateinit var workers: ExecutorService

    /** Highest [startId] delivered so far; used to leave the service in foreground only for the newest task. */
    @Volatile
    private var lastStartId = 0

    override fun onCreate() {
        super.onCreate()
        workers = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "ahura-task-service") }
        createChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val script = intent?.getStringExtra(EXTRA_SCRIPT)
        if (intent?.action != ACTION_RUN || script.isNullOrEmpty()) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val timeoutMs = intent.getLongExtra(EXTRA_TIMEOUT_MS, 0L)
        try {
            startForeground(NOTIFICATION_ID, buildNotification("Ahura task running", "Starting...", true))
        } catch (e: Exception) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        lastStartId = startId
        workers.execute { runTask(script, timeoutMs, startId) }
        return START_NOT_STICKY
    }

    private fun runTask(script: String, timeoutMs: Long, startId: Int) {
        val manager = RuntimeManager.get(applicationContext)
        if (manager.initError != null) {
            // Runtime is broken on this device; surface the reason instead of a confusing error result.
            notify(buildNotification("Ahura task failed", manager.initError, false))
            stopForeground(STOP_FOREGROUND_DETACH)
            stopSelf(startId)
            return
        }
        val tail = StringBuilder()
        var lastNotify = 0L
        try {
            val handle = manager.serviceExecutor.executeShellStreaming(
                script,
                manager.workspace.path,
                timeoutMs,
                object : ExecutionListener {
                    override fun onOutput(processId: Int, stream: StreamKind, text: String) {
                        synchronized(tail) {
                            tail.append(text)
                            if (tail.length > 3000) tail.delete(0, tail.length - 3000)
                        }
                        val now = System.currentTimeMillis()
                        if (now - lastNotify > 1000L) {
                            lastNotify = now
                            notify(buildNotification("Ahura task running", lastLine(tail.toString()), true))
                        }
                    }
                },
            )
            val result = handle.await()
            val dir = File(manager.workspace, ".ahura/jobs")
            dir.mkdirs()
            val file = File(dir, "service-${System.currentTimeMillis()}.txt")
            try {
                file.writeText(
                    "script:\n$script\n\nexit: ${result.exitCode}\nsuccess: ${result.success}\ndurationMs: ${result.duration}\n" +
                        "\n--- stdout ---\n${result.stdout}\n--- stderr ---\n${result.stderr}\n",
                )
            } catch (_: Exception) {
            }
            notify(buildNotification("Ahura task finished", "exit ${result.exitCode} (${result.duration} ms) - ${file.name}", false))
        } catch (t: Throwable) {
            notify(buildNotification("Ahura task failed", t.message ?: t.javaClass.simpleName, false))
        } finally {
            // Only drop the foreground notification when no newer task has been delivered,
            // otherwise we'd strip it while a queued successor is about to run.
            if (startId == lastStartId) stopForeground(STOP_FOREGROUND_DETACH)
            stopSelf(startId)
        }
    }

    private fun lastLine(text: String): String {
        val trimmed = text.trimEnd()
        if (trimmed.isEmpty()) return "Running..."
        val line = trimmed.substringAfterLast('\n')
        return if (line.length > 120) line.take(120) + "..." else line
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(CHANNEL_ID, getString(R.string.channel_tasks), NotificationManager.IMPORTANCE_LOW)
        channel.description = getString(R.string.channel_tasks_desc)
        nm.createNotificationChannel(channel)
    }

    private fun notify(notification: Notification) {
        try {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification)
        } catch (_: Exception) {
        }
    }

    private fun buildNotification(title: String, text: String, ongoing: Boolean): Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentIntent(contentIntent)
            .setOngoing(ongoing)
            .setOnlyAlertOnce(true)
            .build()
    }

    companion object {
        const val ACTION_RUN = "com.ahura.miniruntime.action.RUN_TASK"
        const val EXTRA_SCRIPT = "script"
        const val EXTRA_TIMEOUT_MS = "timeoutMs"
        private const val CHANNEL_ID = "runtime_tasks"
        private const val NOTIFICATION_ID = 4201

        /** Start a long command in the foreground service. 0 timeout means the runtime default. */
        fun start(context: Context, script: String, timeoutMs: Long = 0L) {
            val intent = Intent(context, RuntimeTaskService::class.java)
                .setAction(ACTION_RUN)
                .putExtra(EXTRA_SCRIPT, script)
                .putExtra(EXTRA_TIMEOUT_MS, timeoutMs)
            context.startForegroundService(intent)
        }
    }
}
