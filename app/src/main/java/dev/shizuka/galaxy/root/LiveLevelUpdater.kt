// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import java.io.File

/**
 * Applies a new quality-lock level (1..5) directly to the running A2DP aptX
 * encoder via Qualcomm AGM (`native/agmlock`), avoiding any A2DP stream
 * suspend/resume when the graph already has its IMCL link stripped.
 */
class LiveLevelUpdater(moduleDir: File, private val sidebands: Boolean = false) {
    private val tool = File(moduleDir, "native/agmlock")

    data class Result(val applied: Boolean, val detail: String)

    fun apply(level: Int): Result {
        if (level !in 1..5) return Result(false, "level $level out of range")
        if (!tool.isFile) return Result(false, "${tool.path} missing")
        return runCatching {
            val cmd = mutableListOf(tool.path, level.toString())
            if (sidebands) cmd += "--sidebands"
            val pb = ProcessBuilder(cmd)
            pb.environment()["LD_LIBRARY_PATH"] = "/system/lib64:/vendor/lib64"
            val out = Sys.runProcess(pb, 3_000L, "timeout")
            if (out.code == -1 && out.text == "timeout") return Result(false, "timeout")
            Result(out.code == 0, out.text.ifEmpty { "exit ${out.code}" })
        }.getOrElse { Result(false, it.message ?: it.toString()) }
    }
}
