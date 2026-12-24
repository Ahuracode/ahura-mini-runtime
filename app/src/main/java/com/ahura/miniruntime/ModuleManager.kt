package com.ahura.miniruntime

import android.content.Context
import org.json.JSONObject
import java.io.File

/** An optional native module. None are bundled in the core APK. */
data class RuntimeModule(
    val id: String,
    val name: String,
    val description: String,
    val nativeLibs: List<String>,
    val applets: List<String>,
    val install: String,
    val limits: List<String>,
    val notes: String,
    /** True when every native library of the module is present in the app's native library directory. */
    val presentOnDevice: Boolean,
)

/**
 * Reads the module manifests from `assets/modules/<id>/module.json` (source of truth:
 * `runtime/modules/<id>/module.json`).
 *
 * Modularity rule: the core only needs BusyBox + ash. A module is an independent,
 * removable add-on. To enable one, its executables are shipped as additional
 * `libahura_module_*.so` files in `jniLibs/<abi>` (extracted to the read-only native
 * library directory and executed from there, like BusyBox). Modules are never downloaded
 * into the workspace as ELF files, because Android 10+ blocks executing those (W^X).
 */
class ModuleManager(private val context: Context) {

    private val nativeLibDir: File = File(context.applicationInfo.nativeLibraryDir)

    fun modules(): List<RuntimeModule> {
        val ids = try {
            context.assets.list("modules")?.filterNotNull()?.sorted() ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
        return ids.mapNotNull { load(it) }
    }

    private fun load(id: String): RuntimeModule? = try {
        val json = context.assets.open("modules/$id/module.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
        val obj = JSONObject(json)
        val libs = ArrayList<String>()
        val libArray = obj.optJSONArray("nativeLibs")
        if (libArray != null) {
            for (i in 0 until libArray.length()) {
                libArray.optJSONObject(i)?.optString("lib")?.takeIf { it.isNotEmpty() }?.let { libs.add(it) }
            }
        }
        val applets = ArrayList<String>()
        val appletArray = obj.optJSONArray("applets")
        if (appletArray != null) {
            for (i in 0 until appletArray.length()) applets.add(appletArray.optString(i))
        }
        val limits = ArrayList<String>()
        val limitArray = obj.optJSONArray("limits")
        if (limitArray != null) {
            for (i in 0 until limitArray.length()) limits.add(limitArray.optString(i))
        }
        RuntimeModule(
            id = obj.optString("id", id),
            name = obj.optString("name", id),
            description = obj.optString("description", ""),
            nativeLibs = libs,
            applets = applets,
            install = obj.optString("install", ""),
            limits = limits,
            notes = obj.optString("notes", ""),
            presentOnDevice = libs.isNotEmpty() && libs.all { File(nativeLibDir, it).isFile },
        )
    } catch (e: Exception) {
        null
    }

    /** Short status line for the UI. */
    fun summary(): String {
        val all = modules()
        if (all.isEmpty()) return "Modules: no manifests"
        val present = all.count { it.presentOnDevice }
        return "Optional modules: ${all.joinToString(", ") { it.id }} (built in: $present of ${all.size}; core ships none)"
    }
}
