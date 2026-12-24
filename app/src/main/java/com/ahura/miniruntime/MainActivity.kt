package com.ahura.miniruntime

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.ahura.miniruntime.executor.ConfirmationHandler
import com.ahura.miniruntime.executor.ConfirmationRequest
import com.ahura.miniruntime.executor.ExecutionHandle
import com.ahura.miniruntime.executor.ExecutionListener
import com.ahura.miniruntime.executor.ExecutionResult
import com.ahura.miniruntime.executor.RuntimeSelfTest
import com.ahura.miniruntime.executor.StreamKind
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Minimal Android front end for the runtime. It is a diagnostic console, not a terminal
 * emulator and not a chat UI: the agent uses the Kotlin API directly, never this screen.
 *
 * Buttons:
 *   Run              run the typed command through the guarded executor (asks before destructive commands)
 *   Cancel           cancel all running commands (process groups are killed)
 *   Self-test        run the on-device checks (busybox --list, ls, pwd, sh, files, concurrency, cancel, timeout, ...)
 *   Clear            clear the output
 *   Run as task      run the typed command in the foreground service with a notification
 */
class MainActivity : Activity() {

    private lateinit var manager: RuntimeManager
    private lateinit var statusView: TextView
    private lateinit var outputView: TextView
    private lateinit var commandInput: EditText
    private lateinit var scroll: ScrollView
    private lateinit var runButton: Button

    @Volatile
    private var currentHandle: ExecutionHandle? = null

    private val confirmationHandler = ConfirmationHandler { request -> askUser(request) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        manager = RuntimeManager.get(this)
        manager.confirmationHandler = confirmationHandler
        buildUi()
        refreshStatus()
        requestNotificationPermissionIfNeeded()
        appendOutput(manager.statusText() + "\n\nReady. Type a shell command and press Run, or press Self-test.\n")
    }

    override fun onDestroy() {
        if (manager.confirmationHandler === confirmationHandler) manager.confirmationHandler = null
        super.onDestroy()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(10))
            setBackgroundColor(Color.rgb(247, 247, 245))
        }

        val title = TextView(this).apply {
            text = "Ahura Mini Runtime"
            textSize = 20f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.rgb(11, 79, 58))
        }
        root.addView(title)

        statusView = TextView(this).apply {
            textSize = 11f
            setTextColor(Color.rgb(60, 60, 60))
            setPadding(0, dp(4), 0, dp(8))
            setTextIsSelectable(true)
        }
        root.addView(statusView)

        commandInput = EditText(this).apply {
            hint = "echo Ahura && pwd"
            textSize = 14f
            typeface = Typeface.MONOSPACE
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            minLines = 2
            maxLines = 4
            setTextColor(Color.rgb(20, 20, 20))
            setBackgroundColor(Color.WHITE)
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        root.addView(commandInput, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val buttonRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(4))
        }
        runButton = addButton(buttonRow, "Run") { runCommand() }
        addButton(buttonRow, "Cancel") { cancelAll() }
        addButton(buttonRow, "Self-test") { runSelfTest() }
        addButton(buttonRow, "Clear") { outputView.text = "" }
        root.addView(buttonRow)

        val taskRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        addButton(taskRow, "Run as background task") { runAsTask() }
        root.addView(taskRow)

        scroll = ScrollView(this).apply {
            setBackgroundColor(Color.rgb(24, 28, 27))
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        outputView = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.rgb(225, 235, 230))
            setTextIsSelectable(true)
        }
        scroll.addView(outputView, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        setContentView(root)
    }

    private fun addButton(row: LinearLayout, label: String, onClick: () -> Unit): Button {
        val button = Button(this).apply {
            text = label
            textSize = 12f
            isAllCaps = false
            setOnClickListener { onClick() }
        }
        row.addView(button, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return button
    }

    private fun refreshStatus() {
        statusView.text = manager.statusText()
    }

    private fun appendOutput(text: String) {
        outputView.append(text)
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun runCommand() {
        val script = commandInput.text.toString()
        if (script.isBlank()) return
        if (manager.initError != null) {
            appendOutput("\nRuntime not ready: ${manager.initError}\n")
            return
        }
        commandInput.setText("")
        appendOutput("\n$ " + (if (script.length > 300) script.take(300) + "..." else script) + "\n")
        runButton.isEnabled = false
        Thread({
            try {
                val handle = manager.uiExecutor.executeShellStreaming(
                    script,
                    manager.workspace.path,
                    0L,
                    object : ExecutionListener {
                        override fun onStart(processId: Int) {
                            runOnUiThread { refreshStatus() }
                        }

                        override fun onOutput(processId: Int, stream: StreamKind, text: String) {
                            runOnUiThread { appendOutput(text) }
                        }

                        override fun onFinish(processId: Int, result: ExecutionResult) {
                            runOnUiThread {
                                val prefix = if (result.stdout.isNotEmpty() && !result.stdout.endsWith("\n")) "\n" else ""
                                appendOutput("$prefix[exit ${result.exitCode}, ${result.duration} ms]\n")
                                refreshStatus()
                            }
                        }
                    },
                )
                currentHandle = handle
                handle.await()
                currentHandle = null
            } catch (t: Throwable) {
                runOnUiThread { appendOutput("\n[error] ${t.javaClass.simpleName}: ${t.message}\n") }
            } finally {
                runOnUiThread {
                    runButton.isEnabled = true
                    refreshStatus()
                }
            }
        }, "ahura-ui-run").start()
    }

    private fun cancelAll() {
        val count = manager.processManager.cancelAll()
        appendOutput("\n[cancel requested for $count command(s)]\n")
        refreshStatus()
    }

    private fun runSelfTest() {
        if (manager.initError != null) {
            appendOutput("\nRuntime not ready: ${manager.initError}\n")
            return
        }
        appendOutput("\n$ self-test\n")
        Thread({
            val results = try {
                RuntimeSelfTest(manager.executor, manager.processManager, manager.workspace).run()
            } catch (t: Throwable) {
                runOnUiThread { appendOutput("\n[error] self-test crashed: ${t.message}\n") }
                emptyList()
            }
            runOnUiThread {
                appendOutput(RuntimeSelfTest.render(results) + "\n")
                refreshStatus()
            }
        }, "ahura-selftest").start()
    }

    private fun runAsTask() {
        val script = commandInput.text.toString()
        if (script.isBlank()) return
        try {
            RuntimeTaskService.start(this, script)
            appendOutput("\n[background task started: see the notification]\n")
        } catch (t: Throwable) {
            appendOutput("\n[could not start background task] ${t.javaClass.simpleName}: ${t.message}\n")
        }
    }

    /** Called on a worker thread. Shows a dialog on the UI thread and waits for the answer. */
    private fun askUser(request: ConfirmationRequest): Boolean {
        val latch = CountDownLatch(1)
        val approved = AtomicBoolean(false)
        val message = buildString {
            appendLine("This command needs your confirmation:")
            appendLine()
            appendLine(request.command.take(600))
            appendLine()
            appendLine("Reasons:")
            for (reason in request.reasons) appendLine("- $reason")
        }
        runOnUiThread {
            AlertDialog.Builder(this)
                .setTitle("Confirm command")
                .setMessage(message)
                .setPositiveButton("Run") { dialog, _ ->
                    approved.set(true)
                    dialog.dismiss()
                    latch.countDown()
                }
                .setNegativeButton("Cancel") { dialog, _ ->
                    dialog.dismiss()
                    latch.countDown()
                }
                .setOnCancelListener { latch.countDown() }
                .show()
        }
        latch.await(120, TimeUnit.SECONDS)
        return approved.get()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 10)
        }
    }
}
