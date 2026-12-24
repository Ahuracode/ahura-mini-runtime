package com.ahura.miniruntime

import com.ahura.miniruntime.executor.EnvironmentManager
import java.io.File

/** Shared setup for host JVM tests. Uses the x86_64 BusyBox and JNI helper built by scripts/test-host.sh. */
object HostFixture {
    val busybox: File by lazy {
        val path = System.getProperty("ahura.host.busybox") ?: error("system property ahura.host.busybox is not set")
        val file = File(path)
        check(file.isFile) { "host busybox not found at $path; run scripts/test-host.sh" }
        file
    }

    val nativeLibrary: File by lazy {
        val path = System.getProperty("ahura.native.library") ?: error("system property ahura.native.library is not set")
        val file = File(path)
        check(file.isFile) { "host libahura_proc.so not found at $path; run scripts/test-host.sh" }
        file
    }

    fun applets(): List<String> {
        val candidates = listOf(
            File("runtime/config/applets.txt"),
            File("../runtime/config/applets.txt"),
            File("../../runtime/config/applets.txt"),
        )
        val file = candidates.firstOrNull { it.isFile } ?: error("runtime/config/applets.txt not found")
        return file.readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
    }

    fun environment(workspace: File): EnvironmentManager {
        val env = EnvironmentManager(busybox.parentFile.absolutePath, busybox.absolutePath, workspace)
        env.prepareWorkspace(applets())
        return env
    }
}
