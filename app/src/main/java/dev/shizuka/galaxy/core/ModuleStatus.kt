// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.core

import java.io.File
import org.json.JSONObject

/** Snapshot of the module as seen from root. Shared by the helper, the CLI and the app. */
data class ModuleStatus(
    val moduleVersion: String?,
    val moduleEnabled: Boolean,
    val helperRunning: Boolean,
    val oldModulePresent: Boolean,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("module_version", moduleVersion ?: JSONObject.NULL)
        .put("module_enabled", moduleEnabled)
        .put("helper_running", helperRunning)
        .put("old_module_present", oldModulePresent)

    companion object {
        fun fromJson(json: JSONObject) = ModuleStatus(
            moduleVersion = json.optString("module_version").ifEmpty { null },
            moduleEnabled = json.optBoolean("module_enabled"),
            helperRunning = json.optBoolean("helper_running"),
            oldModulePresent = json.optBoolean("old_module_present"),
        )

        /** Reads the status from the filesystem. Needs root. */
        fun read(): ModuleStatus {
            val dir = File(Paths.MODULE_DIR)
            val props = File(dir, "module.prop").takeIf { it.isFile }?.readLines()
                ?.mapNotNull { line -> line.split('=', limit = 2).takeIf { it.size == 2 } }
                ?.associate { (k, v) -> k to v }
            val pid = File(Paths.HELPER_PID).takeIf { it.isFile }?.readText()?.trim()
            return ModuleStatus(
                moduleVersion = props?.get("version"),
                moduleEnabled = dir.isDirectory && !File(dir, "disable").exists(),
                helperRunning = pid != null && File("/proc/$pid/cmdline").let {
                    it.exists() && it.readText().startsWith("shizuka-helper")
                },
                oldModulePresent = File(Paths.OLD_MODULE_DIR).let {
                    it.isDirectory && !File(it, "remove").exists()
                },
            )
        }
    }
}
