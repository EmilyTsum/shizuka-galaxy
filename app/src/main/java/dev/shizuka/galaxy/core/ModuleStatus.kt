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
    /** The build stamp tools/build-module.sh writes into module.prop (commit and time), or null. */
    val moduleBuild: String? = null,
    /** A flashed module waits for the next boot and will replace the installed one then. */
    val updatePending: Boolean = false,
    /** The build stamp of the pending module, or null. */
    val pendingBuild: String? = null,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("module_version", moduleVersion ?: JSONObject.NULL)
        .put("module_enabled", moduleEnabled)
        .put("helper_running", helperRunning)
        .put("old_module_present", oldModulePresent)
        .put("module_build", moduleBuild ?: JSONObject.NULL)
        .put("module_update_pending", updatePending)
        .put("pending_build", pendingBuild ?: JSONObject.NULL)

    companion object {
        fun fromJson(json: JSONObject) = ModuleStatus(
            moduleVersion = json.optStringOrNull("module_version"),
            moduleEnabled = json.optBoolean("module_enabled"),
            helperRunning = json.optBoolean("helper_running"),
            oldModulePresent = json.optBoolean("old_module_present"),
            moduleBuild = json.optStringOrNull("module_build"),
            updatePending = json.optBoolean("module_update_pending"),
            pendingBuild = json.optStringOrNull("pending_build"),
        )

        /** `key=value` lines of a module.prop, or null when [dir] has none. */
        internal fun props(dir: File): Map<String, String>? =
            runCatching { File(dir, "module.prop").readLines() }.getOrNull()
                ?.mapNotNull { line -> line.split('=', limit = 2).takeIf { it.size == 2 } }
                ?.associate { (k, v) -> k.trim() to v.trim() }

        /** Parses a positive integer PID from [pidFile], or null if missing/corrupt. */
        internal fun readHelperPid(pidFile: File = File(Paths.HELPER_PID)): Int? =
            runCatching { pidFile.readText().trim().toIntOrNull()?.takeIf { it > 0 } }.getOrNull()

        /** Checks whether the recorded helper PID is running `shizuka-helper`, without TOCTOU exceptions. */
        internal fun isHelperRunning(
            pidFile: File = File(Paths.HELPER_PID),
            procRoot: File = File("/proc"),
        ): Boolean {
            val pid = readHelperPid(pidFile) ?: return false
            return runCatching {
                val argv0 = File(procRoot, "$pid/cmdline").readText().split('\u0000', limit = 2).firstOrNull()
                argv0 == "shizuka-helper"
            }.getOrDefault(false)
        }

        /** Reads the status from the filesystem. Needs root. */
        fun read(): ModuleStatus {
            val dir = File(Paths.MODULE_DIR)
            val props = props(dir)
            val pending = File(Paths.MODULE_UPDATE_DIR)
            return ModuleStatus(
                moduleVersion = props?.get("version")?.ifEmpty { null },
                moduleEnabled = dir.isDirectory && !File(dir, "disable").exists(),
                helperRunning = isHelperRunning(),
                oldModulePresent = File(Paths.OLD_MODULE_DIR).let {
                    it.isDirectory && !File(it, "remove").exists()
                },
                moduleBuild = props?.get("build")?.ifEmpty { null },
                updatePending = pending.isDirectory,
                pendingBuild = props(pending)?.get("build")?.ifEmpty { null },
            )
        }
    }
}
