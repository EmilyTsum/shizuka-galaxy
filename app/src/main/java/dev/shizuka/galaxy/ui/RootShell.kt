// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import dev.shizuka.galaxy.core.stringOrNull
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Runs the `shizuka` CLI as root. The app talks to root only through the CLI. */
object RootShell {
    /**
     * The module's CLI script, run by path: /system/bin/shizuka only exists once
     * the root manager has mounted the module, i.e. after the reboot that
     * follows an install, and until then the files are in modules_update.
     */
    private const val CLI = "S=/data/adb/modules/shizuka_galaxy/system/bin/shizuka; " +
        "[ -f \"\$S\" ] || S=/data/adb/modules_update/shizuka_galaxy/system/bin/shizuka; exec sh \"\$S\""

    private const val TIMEOUT_SECONDS = 130L

    /** Starts `shizuka <args>` as root. Arguments must be plain words. */
    fun start(vararg args: String): Process {
        require(args.all { WORD.matches(it) }) { "unsafe argument" }
        return ProcessBuilder("su", "-c", "$CLI ${args.joinToString(" ")}").redirectErrorStream(false).start()
    }

    fun shizukaJson(vararg args: String): JSONObject {
        val proc = start("--json", *args)
        runCatching { proc.outputStream.close() }
        var out = ""
        var err = ""
        val outThread = Thread({
            out = runCatching { proc.inputStream.bufferedReader().readText() }.getOrDefault("")
        }, "shizuka-stdout").apply {
            isDaemon = true
            start()
        }
        val errThread = Thread({
            err = runCatching { proc.errorStream.bufferedReader().readText() }.getOrDefault("")
        }, "shizuka-stderr").apply {
            isDaemon = true
            start()
        }
        val finished = try {
            proc.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            proc.destroyForcibly()
            Thread.currentThread().interrupt()
            throw IOException("shizuka interrupted", e)
        }
        if (!finished) {
            proc.destroyForcibly()
            outThread.join(500)
            errThread.join(500)
            throw IOException("shizuka timed out after ${TIMEOUT_SECONDS}s")
        }
        outThread.join(2000)
        errThread.join(2000)
        val code = proc.exitValue()
        if (code != 0) {
            // Requests answer with JSON even when they fail; prefer its message.
            val message = runCatching { JSONObject(out).stringOrNull("message") }.getOrNull()
            throw IOException(message ?: err.trim().ifEmpty { "shizuka exited $code" })
        }
        return JSONObject(out)
    }

    private val WORD = Regex("[A-Za-z0-9_.:-]+")
}
