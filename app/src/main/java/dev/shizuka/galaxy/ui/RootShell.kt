// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import org.json.JSONObject
import java.io.IOException

/** Runs the `shizuka` CLI as root. The app talks to root only through the CLI. */
object RootShell {
    /**
     * The module's CLI script, run by path: /system/bin/shizuka only exists once
     * the root manager has mounted the module, i.e. after the reboot that
     * follows an install, and until then the files are in modules_update.
     */
    private const val CLI = "S=/data/adb/modules/shizuka_galaxy/system/bin/shizuka; " +
        "[ -f \$S ] || S=/data/adb/modules_update/shizuka_galaxy/system/bin/shizuka; sh \$S"

    /** Starts `shizuka <args>` as root. Arguments must be plain words. */
    fun start(vararg args: String): Process {
        require(args.all { WORD.matches(it) }) { "unsafe argument" }
        return ProcessBuilder("su", "-c", "$CLI ${args.joinToString(" ")}").redirectErrorStream(false).start()
    }

    fun shizukaJson(vararg args: String): JSONObject {
        val proc = start("--json", *args)
        val out = proc.inputStream.bufferedReader().readText()
        val err = proc.errorStream.bufferedReader().readText()
        val code = proc.waitFor()
        if (code != 0) {
            // Requests answer with JSON even when they fail; prefer its message.
            val message = runCatching { JSONObject(out).optString("message") }.getOrNull()?.ifEmpty { null }
            throw IOException(message ?: err.trim().ifEmpty { "shizuka exited $code" })
        }
        return JSONObject(out)
    }

    private val WORD = Regex("[A-Za-z0-9_.:-]+")
}
