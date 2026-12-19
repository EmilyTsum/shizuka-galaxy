// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.core

import java.io.File
import java.util.UUID
import org.json.JSONObject

/**
 * CLI -> helper requests for operations that mount files or restart services.
 * The helper is the only process that changes mounts, so they never race.
 * The CLI drops "<id>.req" into the queue and waits for "<id>.res".
 */
object Requests {
    val DIR = File(Paths.STATE_DIR, "requests")
    private const val STALE_RES_MS = 10L * 60L * 1_000L
    private const val SWEEP_INTERVAL_NS = 60L * 1_000_000_000L
    private const val NO_PID_GRACE_NS = 2_000_000_000L
    @Volatile private var lastSweepNs = 0L

    private fun sweepStaleResponses(nowNs: Long) {
        if (lastSweepNs != 0L && nowNs - lastSweepNs < SWEEP_INTERVAL_NS) return
        lastSweepNs = nowNs
        val cutoffMs = System.currentTimeMillis() - STALE_RES_MS
        DIR.listFiles { f -> f.isFile && (f.name.endsWith(".res") || f.name.endsWith(".req")) }?.forEach { f ->
            if (f.lastModified() in 1L until cutoffMs) f.delete()
        }
    }

    /** Sends [request] and waits for the helper's answer. Null on timeout, corrupt response, or helper restart/death. */
    fun call(request: JSONObject, timeoutMs: Long = 120_000): JSONObject? {
        RootFiles.ensureDir(DIR, 0b111_000_000)
        val startNs = System.nanoTime()
        sweepStaleResponses(startNs)
        val initialPid = ModuleStatus.readHelperPid()
        val id = UUID.randomUUID().toString()
        val req = File(DIR, "$id.req")
        val res = File(DIR, "$id.res")
        RootFiles.writeAtomic(req, request.toString(), 0b110_000_000)
        val timeoutNs = timeoutMs.coerceIn(0L, Long.MAX_VALUE / 1_000_000L) * 1_000_000L
        var polls = 0
        while (System.nanoTime() - startNs < timeoutNs) {
            if (res.isFile) {
                val answer = runCatching { JSONObject(res.readText()) }.getOrNull()
                res.delete()
                return answer
            }
            if (++polls % 10 == 0) {
                val helperDead = if (initialPid != null) {
                    val curPid = ModuleStatus.readHelperPid()
                    curPid != initialPid || !ModuleStatus.isHelperRunning()
                } else {
                    System.nanoTime() - startNs >= NO_PID_GRACE_NS && !ModuleStatus.isHelperRunning()
                }
                if (helperDead) {
                    if (res.isFile) {
                        val answer = runCatching { JSONObject(res.readText()) }.getOrNull()
                        res.delete()
                        return answer
                    }
                    req.delete()
                    res.delete()
                    return null
                }
            }
            Thread.sleep(50)
        }
        req.delete()
        res.delete()
        return null
    }

    /** Pending requests, oldest first. Each is removed once taken. */
    fun take(): List<Pair<String, JSONObject?>> {
        sweepStaleResponses(System.nanoTime())
        val raw = DIR.listFiles { f -> f.name.endsWith(".req") }
        if (raw.isNullOrEmpty()) return emptyList()
        val files = if (raw.size > 1) raw.sortedBy { it.lastModified() } else raw.asList()
        return files.map { f ->
            val id = f.name.removeSuffix(".req")
            val body = runCatching { JSONObject(f.readText()) }.getOrNull()
            f.delete()
            id to body
        }
    }

    fun answer(id: String, result: JSONObject) {
        RootFiles.writeAtomic(File(DIR, "$id.res"), result.toString(), 0b110_000_000)
    }

    /** An answer: [ok] and a message for the person who asked. */
    fun reply(ok: Boolean, message: String): JSONObject = JSONObject().put("ok", ok).put("message", message)
    fun ok(message: String) = reply(true, message)
    fun fail(message: String) = reply(false, message)
}
