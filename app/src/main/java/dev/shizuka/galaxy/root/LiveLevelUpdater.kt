// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Applies a new quality-lock level (1..5) directly to the running A2DP aptX
 * encoder via Qualcomm AGM (`native/agmlock`), avoiding any A2DP stream
 * suspend/resume when the graph already has its IMCL link stripped.
 */
class LiveLevelUpdater(moduleDir: File) {
    private val tool = File(moduleDir, "native/agmlock")

    data class Result(val applied: Boolean, val detail: String)

    fun apply(level: Int): Result {
        if (level !in 1..5) return Result(false, "level $level out of range")
        if (!tool.isFile) return Result(false, "${tool.path} missing")
        return runCatching {
            val pb = ProcessBuilder(tool.path, level.toString()).redirectErrorStream(true)
            pb.environment()["LD_LIBRARY_PATH"] = "/system/lib64:/vendor/lib64"
            val p = pb.start()
            p.outputStream.close()
            val out = p.inputStream.bufferedReader().readText().trim()
            if (!p.waitFor(3, TimeUnit.SECONDS)) {
                p.destroyForcibly()
                return Result(false, "timeout")
            }
            Result(p.exitValue() == 0, out.ifEmpty { "exit ${p.exitValue()}" })
        }.getOrElse { Result(false, it.message ?: it.toString()) }
    }
}
