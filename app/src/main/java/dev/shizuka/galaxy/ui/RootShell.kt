// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import dev.shizuka.galaxy.core.stringOrNull
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Runs the `shizuka` CLI as root. The app talks to root only through the CLI. */
object RootShell {
    /**
     * The module's CLI script, run by path: /system/bin/shizuka only exists once
     * the root manager has mounted the module, i.e. after the reboot that
     * follows an install, and until then the files are in modules_update.
     */
    private const val CLI = "S=/data/adb/modules/shizuka_galaxy/system/bin/shizuka; " +
        "[ -f \"\$S\" ] || S=/data/adb/modules_update/shizuka_galaxy/system/bin/shizuka; exec sh \"\$S\""

    private const val TIMEOUT_SECONDS = 310L

    /** Starts `shizuka <args>` as root. Arguments must be plain words. */
    fun start(vararg args: String): Process {
        require(args.all { WORD.matches(it) }) { "unsafe argument" }
        return ProcessBuilder("su", "-c", "$CLI ${args.joinToString(" ")}").redirectErrorStream(false).start()
    }

    fun shizukaJson(vararg args: String, timeoutSeconds: Long = TIMEOUT_SECONDS): JSONObject {
        val proc = start("--json", *args)
        runCatching { proc.outputStream.close() }
        val out = AtomicReference("")
        val err = AtomicReference("")
        val outThread = Thread({
            out.set(runCatching { proc.inputStream.bufferedReader().use { it.readText() } }.getOrDefault(""))
        }, "shizuka-stdout").apply {
            isDaemon = true
            start()
        }
        val errThread = Thread({
            err.set(runCatching { proc.errorStream.bufferedReader().use { it.readText() } }.getOrDefault(""))
        }, "shizuka-stderr").apply {
            isDaemon = true
            start()
        }
        try {
            val finished = try {
                proc.waitFor(timeoutSeconds, TimeUnit.SECONDS)
            } catch (e: InterruptedException) {
                proc.destroyForcibly()
                Thread.currentThread().interrupt()
                throw IOException("shizuka interrupted", e)
            }
            if (!finished) {
                proc.destroyForcibly()
                outThread.join(500)
                errThread.join(500)
                throw IOException("shizuka timed out after ${timeoutSeconds}s")
            }
            outThread.join(2000)
            errThread.join(2000)
            val code = proc.exitValue()
            val outText = out.get()
            if (code != 0) {
                // Requests answer with JSON even when they fail; prefer its message.
                val message = runCatching { JSONObject(outText).stringOrNull("message") }.getOrNull()
                throw IOException(message ?: err.get().trim().ifEmpty { "shizuka exited $code" })
            }
            return try {
                JSONObject(outText)
            } catch (e: JSONException) {
                throw IOException("invalid shizuka response", e)
            }
        } finally {
            runCatching { proc.inputStream.close() }
            runCatching { proc.errorStream.close() }
            runCatching { proc.outputStream.close() }
        }
    }

    private val WORD = Regex("[A-Za-z0-9_.:-]+")
}
