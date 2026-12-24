package com.ahura.miniruntime.executor

/** Small public view of the native helper's state, for the app UI. */
object RuntimeInfo {
    /** True when libahura_proc.so is loaded and commands can be started. */
    fun isNativeProcessAvailable(): Boolean = NativeProcess.isAvailable

    /** Load error message, or null when the helper is available. */
    fun nativeLoadError(): String? = NativeProcess.loadFailure()?.message
}
