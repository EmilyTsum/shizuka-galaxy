// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import org.json.JSONObject
import java.io.IOException

/** Runs the `shizuka` CLI as root. The app talks to root only through the CLI. */
object RootShell {
    fun shizukaJson(vararg args: String): JSONObject {
        val cmd = (listOf("shizuka", "--json") + args).joinToString(" ")
        val proc = ProcessBuilder("su", "-c", cmd).redirectErrorStream(false).start()
        val out = proc.inputStream.bufferedReader().readText()
        val err = proc.errorStream.bufferedReader().readText()
        val code = proc.waitFor()
        if (code != 0) throw IOException("shizuka exited $code: $err")
        return JSONObject(out)
    }
}
