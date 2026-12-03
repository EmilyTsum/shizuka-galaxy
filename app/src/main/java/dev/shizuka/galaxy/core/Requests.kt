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

    /** Sends [request] and waits for the helper's answer. Null on timeout. */
    fun call(request: JSONObject, timeoutMs: Long = 120_000): JSONObject? {
        RootFiles.ensureDir(DIR, 0b111_000_000)
        val id = UUID.randomUUID().toString()
        val res = File(DIR, "$id.res")
        RootFiles.writeAtomic(File(DIR, "$id.req"), request.toString(), 0b110_000_000)
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (res.isFile) {
                val answer = JSONObject(res.readText())
                res.delete()
                return answer
            }
            Thread.sleep(50)
        }
        File(DIR, "$id.req").delete()
        return null
    }

    /** Pending requests, oldest first. Each is removed once taken. */
    fun take(): List<Pair<String, JSONObject?>> {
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
