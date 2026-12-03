// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.core

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.json.JSONObject

/**
 * The quality lock's SHZQL01 record (native/qlock/qlock.h, struct shz_state),
 * read from the audio HAL's memory. Needs root.
 */
data class QlockState(
    val sequence: Long,
    val fills: Long,
    val fillLevel: Long,
    val fillExpectedRate: Long,
    val fillStripped: Long,
    val initRate: Long,
    val initMode: Long,
    val initR3: Long,
    val allocRc: Long,
    val sendRc: Int,
    val ack: Long,
    val ackStatus: Long,
    val applied: Long,
    val failed: Long,
    val rateMismatch: Long,
    val lastResult: Long,
    val lastChangeNs: Long,
    val fillPort: Long,
    val inits: Long,
    val initPort: Long,
    val initOk: Boolean,
    val initArmed: Boolean,
    val initLevel: Long,
    val unarmedInits: Long,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("sequence", sequence).put("fills", fills).put("fill_level", fillLevel)
        .put("fill_expected_rate", fillExpectedRate).put("fill_stripped", fillStripped)
        .put("init_rate", initRate).put("init_mode", "0x" + initMode.toString(16)).put("init_r3", initR3)
        .put("alloc_rc", "0x" + allocRc.toString(16)).put("send_rc", sendRc).put("ack", ack)
        .put("ack_status", "0x" + ackStatus.toString(16)).put("applied", applied).put("failed", failed)
        .put("rate_mismatch", rateMismatch).put("last_result", RESULTS.getOrElse(lastResult.toInt()) { "$lastResult" })
        .put("last_change_ns", lastChangeNs)
        .put("fill_port", "0x" + fillPort.toString(16)).put("inits", inits)
        .put("init_port", "0x" + initPort.toString(16)).put("init_ok", initOk).put("init_armed", initArmed)
        .put("init_level", initLevel).put("unarmed_inits", unarmedInits)

    companion object {
        private const val LIB = "libar-gsl.so"
        private val MAGIC = "SHZQL01\u0000".toByteArray(Charsets.US_ASCII)
        private const val ABI = 2
        private const val BYTES = 120
        val RESULTS = listOf("none", "applied", "rate_mismatch", "init_failed", "cfg_failed")

        /** Finds the record at the start of one of the library's writable mappings. */
        fun read(pid: Int): QlockState? = locate(pid)?.let { readAt(pid, it) }

        /** Address of the record in [pid], or null if the hook is not loaded there. */
        fun locate(pid: Int): Long? {
            val suffix = "/$LIB"
            val starts = ArrayList<Long>(4)
            File("/proc/$pid/maps").useLines { lines ->
                for (line in lines) {
                    if (!line.endsWith(suffix)) continue
                    val sp1 = line.indexOf(' ')
                    if (sp1 <= 0 || sp1 + 2 >= line.length) continue
                    if (line[sp1 + 1] != 'r' || line[sp1 + 2] != 'w') continue
                    val dash = line.indexOf('-')
                    if (dash in 1 until sp1) {
                        starts.add(java.lang.Long.parseUnsignedLong(line.substring(0, dash), 16))
                    }
                }
            }
            if (starts.isEmpty()) return null
            RandomAccessFile("/proc/$pid/mem", "r").use { mem ->
                val b = ByteArray(8)
                for (start in starts) {
                    mem.seek(start)
                    if (mem.read(b) == 8 && b.contentEquals(MAGIC)) return start
                }
            }
            return null
        }

        /** Reads a consistent (even sequence) snapshot at [address]. */
        fun readAt(pid: Int, address: Long): QlockState? {
            RandomAccessFile("/proc/$pid/mem", "r").use { mem ->
                repeat(10) {
                    val b = ByteArray(BYTES)
                    mem.seek(address)
                    if (mem.read(b) != BYTES || !b.copyOfRange(0, 8).contentEquals(MAGIC)) return null
                    val head = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
                    if (head.getInt(8) != ABI || head.getInt(12) != BYTES) return null
                    val s = parse(b)
                    if (s.sequence and 1L == 0L) return s
                    Thread.sleep(5)
                }
            }
            return null
        }

        fun parse(b: ByteArray): QlockState {
            val w = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
            fun u(o: Int) = w.getInt(o).toLong() and 0xffffffffL
            return QlockState(
                sequence = u(16), fills = u(20), fillLevel = u(24), fillExpectedRate = u(28),
                fillStripped = u(32), initRate = u(36), initMode = u(40), initR3 = u(44),
                allocRc = u(48), sendRc = w.getInt(52), ack = u(56), ackStatus = u(60),
                applied = u(64), failed = u(68), rateMismatch = u(72), lastResult = u(76),
                lastChangeNs = w.getLong(80),
                fillPort = u(88), inits = u(92), initPort = u(96), initOk = u(100) != 0L,
                initArmed = u(104) != 0L, initLevel = u(108), unarmedInits = u(112),
            )
        }
    }
}
