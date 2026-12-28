// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.core

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.json.JSONArray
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
    val initMiid: Long = 0,
    val linkP1: Long = 0,
    val linkP2: Long = 0,
    val linkT1: Long = 0,
    val linkT2: Long = 0,
    val linkCount: Long = 0,
    val sends: Long = 0,
    val sendSetcfg: Long = 0,
    val sendLastOpcode: Long = 0,
    val sendHeader: Long = 0,
    val sendSrc: Long = 0,
    val sendMiid: Long = 0,
    val sendPid: Long = 0,
    val sendSize: Long = 0,
    val sendInits: Long = 0,
    val basicCalls: Long = 0,
    val basicSetcfg: Long = 0,
    val basicOpcode: Long = 0,
    val basicHeader: Long = 0,
    val basicSrc: Long = 0,
    val basicMiid: Long = 0,
    val basicPid: Long = 0,
    val basicSize: Long = 0,
    val basicParams: Long = 0,
    val basicBytes: Long = 0,
    val sendLastHeader: Long = 0,
    val sendLastSrc: Long = 0,
    val sendLastMiid: Long = 0,
    val sendLastPid: Long = 0,
    val sendLastSize: Long = 0,
    val sendLastParams: Long = 0,
    val sendSetcfgNonempty: Long = 0,
    val sendMaxBytes: Long = 0,
    val spfEntries: Long = 0,
    val spfModEntries: Long = 0,
    val spfEncInit: Long = 0,
    val spfEncMiid: Long = 0,
    val spfModMiid: Long = 0,
    val spfModPid: Long = 0,
    val spfModSize: Long = 0,
    val linkSg: Long = 0,
    val traceCount: Long = 0,
    val trace: List<TraceEntry> = emptyList(),
    val spfSize: Long = 0,
    val spfHex: String = "",
    val asyncRc: Int = 0,
    val asyncNonzero: Long = 0,
    val asyncOk: Long = 0,
    val sendDstPort: Long = 0,
    val sendSrcDomain: Long = 0,
    val sendDstDomain: Long = 0,
    val sendClientData: Long = 0,
    val sendToken: Long = 0,
    val basicDstPort: Long = 0,
    val basicSrcDomain: Long = 0,
    val basicDstDomain: Long = 0,
    val basicClientData: Long = 0,
    val basicToken: Long = 0,
    val basicSignal: Long = 0,
    val basicCfgPort: Long = 0,
) {
    data class TraceEntry(
        val seq: Long,
        val path: Long,
        val opcode: Long,
        val srcPort: Long,
        val header: Long,
        val miid: Long,
        val pid: Long,
        val size: Long,
        val params: Long,
        val payload: List<Long>,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("seq", seq)
            .put("path", when (path) { 0L -> "spf"; 1L -> "basic"; 2L -> "send"; else -> "$path" })
            .put("opcode", "0x" + opcode.toString(16))
            .put("src", "0x" + srcPort.toString(16))
            .put("header", "0x" + header.toString(16))
            .put("miid", "0x" + miid.toString(16))
            .put("pid", "0x" + pid.toString(16))
            .put("size", size).put("params", params)
            .put("payload", payload.joinToString(",") { "0x" + it.toString(16) })
    }

    fun toJson(): JSONObject = JSONObject()
        .put("sequence", sequence).put("fills", fills).put("fill_level", fillLevel)
        .put("fill_expected_rate", fillExpectedRate).put("fill_stripped", fillStripped)
        .put("init_rate", initRate).put("init_mode", "0x" + initMode.toString(16)).put("init_r3", initR3)
        .put("alloc_rc", "0x" + allocRc.toString(16)).put("send_rc", sendRc).put("ack", ack)
        .put("ack_status", "0x" + ackStatus.toString(16)).put("applied", applied).put("failed", failed)
        .put("rate_mismatch", rateMismatch).put("last_result", RESULTS.getOrElse(if (lastResult in 0L..Int.MAX_VALUE) lastResult.toInt() else -1) { "$lastResult" })
        .put("last_change_ns", lastChangeNs)
        .put("fill_port", "0x" + fillPort.toString(16)).put("inits", inits)
        .put("init_port", "0x" + initPort.toString(16)).put("init_ok", initOk).put("init_armed", initArmed)
        .put("init_level", initLevel).put("unarmed_inits", unarmedInits)
        .put("init_miid", "0x" + initMiid.toString(16))
        .put("link_p1", "0x" + linkP1.toString(16)).put("link_p2", "0x" + linkP2.toString(16))
        .put("link_t1", "0x" + linkT1.toString(16)).put("link_t2", "0x" + linkT2.toString(16))
        .put("link_count", linkCount)
        .put("sends", sends).put("send_setcfg", sendSetcfg)
        .put("send_last_opcode", "0x" + sendLastOpcode.toString(16))
        .put("send_header", "0x" + sendHeader.toString(16))
        .put("send_src", "0x" + sendSrc.toString(16))
        .put("send_miid", "0x" + sendMiid.toString(16))
        .put("send_pid", "0x" + sendPid.toString(16))
        .put("send_size", sendSize).put("send_inits", sendInits)
        .put("basic_calls", basicCalls).put("basic_setcfg", basicSetcfg)
        .put("basic_opcode", "0x" + basicOpcode.toString(16))
        .put("basic_header", "0x" + basicHeader.toString(16))
        .put("basic_src", "0x" + basicSrc.toString(16))
        .put("basic_miid", "0x" + basicMiid.toString(16))
        .put("basic_pid", "0x" + basicPid.toString(16))
        .put("basic_size", basicSize).put("basic_params", basicParams).put("basic_bytes", basicBytes)
        .put("send_last_header", "0x" + sendLastHeader.toString(16))
        .put("send_last_src", "0x" + sendLastSrc.toString(16))
        .put("send_last_miid", "0x" + sendLastMiid.toString(16))
        .put("send_last_pid", "0x" + sendLastPid.toString(16))
        .put("send_last_size", sendLastSize).put("send_last_params", sendLastParams)
        .put("send_setcfg_nonempty", sendSetcfgNonempty).put("send_max_bytes", sendMaxBytes)
        .put("spf_entries", spfEntries).put("spf_mod_entries", spfModEntries)
        .put("spf_enc_init", spfEncInit).put("spf_enc_miid", "0x" + spfEncMiid.toString(16))
        .put("spf_mod_miid", "0x" + spfModMiid.toString(16))
        .put("spf_mod_pid", "0x" + spfModPid.toString(16)).put("spf_mod_size", spfModSize)
        .put("link_sg", "0x" + linkSg.toString(16))
        .put("trace_count", traceCount)
        .put("trace", JSONArray().also { a -> trace.forEach { a.put(it.toJson()) } })
        .put("spf_size", spfSize)
        .put("spf_hex", spfHex)
        .put("async_rc", asyncRc).put("async_nonzero", asyncNonzero).put("async_ok", asyncOk)
        .put("send_dst_port", "0x" + sendDstPort.toString(16))
        .put("send_src_domain", sendSrcDomain).put("send_dst_domain", sendDstDomain)
        .put("send_client_data", sendClientData).put("send_token", "0x" + sendToken.toString(16))
        .put("basic_dst_port", "0x" + basicDstPort.toString(16))
        .put("basic_src_domain", basicSrcDomain).put("basic_dst_domain", basicDstDomain)
        .put("basic_client_data", basicClientData).put("basic_token", "0x" + basicToken.toString(16))
        .put("basic_signal", basicSignal)
        .put("basic_cfg_port", "0x" + basicCfgPort.toString(16))

    companion object {
        private const val LIB = "libar-gsl.so"
        private val MAGIC = "SHZQL01\u0000".toByteArray(Charsets.US_ASCII)
        private const val ABI = 8
        private const val BYTES = 4672
        private const val TRACE_MAX = 24
        private const val TRACE_OFFSET = 288
        private const val TRACE_BYTES = 52
        private const val SPF_SIZE_OFFSET = 1536
        private const val SPF_DUMP_OFFSET = 1540
        private const val SPF_DUMP_MAX = 3072
        val RESULTS = listOf("none", "applied", "rate_mismatch", "init_failed", "cfg_failed")

        /** Finds the record at the start of one of the library's writable mappings. */
        fun read(pid: Int): QlockState? = locate(pid)?.let { readAt(pid, it) }

        internal fun parseMapStarts(lines: Sequence<String>): List<Long> {
            val suffix = "/$LIB"
            val starts = ArrayList<Long>(4)
            for (line in lines) {
                val trimmed = line.removeSuffix(" (deleted)")
                if (!trimmed.endsWith(suffix)) continue
                val sp1 = trimmed.indexOf(' ')
                if (sp1 <= 0 || sp1 + 2 >= trimmed.length) continue
                if (trimmed[sp1 + 1] != 'r' || trimmed[sp1 + 2] != 'w') continue
                val dash = trimmed.indexOf('-')
                if (dash in 1 until sp1) {
                    runCatching { java.lang.Long.parseUnsignedLong(trimmed.substring(0, dash), 16) }
                        .getOrNull()?.let { starts.add(it) }
                }
            }
            return starts
        }

        private fun readFullyOrFalse(mem: RandomAccessFile, buf: ByteArray): Boolean = try {
            mem.readFully(buf)
            true
        } catch (_: java.io.EOFException) {
            false
        }

        /** Address of the record in [pid], or null if the hook is not loaded there. */
        fun locate(pid: Int): Long? {
            val starts = File("/proc/$pid/maps").useLines { parseMapStarts(it) }
            if (starts.isEmpty()) return null
            RandomAccessFile("/proc/$pid/mem", "r").use { mem ->
                val b = ByteArray(8)
                for (start in starts) {
                    try {
                        mem.seek(start)
                        mem.readFully(b)
                    } catch (_: java.io.IOException) {
                        continue
                    }
                    if (b.contentEquals(MAGIC)) return start
                }
            }
            return null
        }

        internal fun hasValidHeader(b: ByteArray): Boolean {
            if (b.size < BYTES || !b.copyOfRange(0, 8).contentEquals(MAGIC)) return false
            val head = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
            return head.getInt(8) == ABI && head.getInt(12) == BYTES
        }

        /** Reads a consistent (double-read seqlock, even sequence) snapshot at [address]. */
        fun readAt(pid: Int, address: Long): QlockState? {
            RandomAccessFile("/proc/$pid/mem", "r").use { mem ->
                val b1 = ByteArray(BYTES)
                val b2 = ByteArray(BYTES)
                repeat(10) {
                    mem.seek(address)
                    if (!readFullyOrFalse(mem, b1) || !hasValidHeader(b1)) return null
                    val s1 = parse(b1)
                    if ((s1.sequence and 1L) == 0L) {
                        mem.seek(address)
                        if (!readFullyOrFalse(mem, b2) || !hasValidHeader(b2)) return null
                        val s2 = parse(b2)
                        if (s1 == s2 && (s1.sequence and 1L) == 0L) return s1
                    }
                    Thread.sleep(5)
                }
            }
            return null
        }

        fun parse(b: ByteArray): QlockState {
            require(b.size >= BYTES) { "QlockState buffer too small: ${b.size} < $BYTES" }
            val w = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
            fun u(o: Int) = w.getInt(o).toLong() and 0xffffffffL
            val trace = ArrayList<TraceEntry>(TRACE_MAX)
            var off = TRACE_OFFSET
            repeat(TRACE_MAX) {
                val seq = u(off)
                if (seq != 0L) {
                    trace += TraceEntry(
                        seq = seq, path = u(off + 4), opcode = u(off + 8), srcPort = u(off + 12),
                        header = u(off + 16), miid = u(off + 20), pid = u(off + 24),
                        size = u(off + 28), params = u(off + 32),
                        payload = listOf(u(off + 36), u(off + 40), u(off + 44), u(off + 48)),
                    )
                }
                off += TRACE_BYTES
            }
            trace.sortBy { it.seq }
            val spfSize = u(SPF_SIZE_OFFSET).coerceAtMost(SPF_DUMP_MAX.toLong())
            val spfHex = if (spfSize > 0L) {
                val sb = StringBuilder(spfSize.toInt() * 2)
                for (i in 0 until spfSize.toInt()) {
                    val v = b[SPF_DUMP_OFFSET + i].toInt() and 0xff
                    sb.append("0123456789abcdef"[v ushr 4]).append("0123456789abcdef"[v and 0xf])
                }
                sb.toString()
            } else ""
            return QlockState(
                sequence = u(16), fills = u(20), fillLevel = u(24), fillExpectedRate = u(28),
                fillStripped = u(32), initRate = u(36), initMode = u(40), initR3 = u(44),
                allocRc = u(48), sendRc = w.getInt(52), ack = u(56), ackStatus = u(60),
                applied = u(64), failed = u(68), rateMismatch = u(72), lastResult = u(76),
                lastChangeNs = w.getLong(80),
                fillPort = u(88), inits = u(92), initPort = u(96), initOk = u(100) != 0L,
                initArmed = u(104) != 0L, initLevel = u(108), unarmedInits = u(112),
                initMiid = u(116), linkP1 = u(120), linkP2 = u(124), linkT1 = u(128), linkT2 = u(132),
                linkCount = u(136),
                sends = u(140), sendSetcfg = u(144), sendLastOpcode = u(148), sendHeader = u(152),
                sendSrc = u(156), sendMiid = u(160), sendPid = u(164), sendSize = u(168), sendInits = u(172),
                basicCalls = u(176), basicSetcfg = u(180), basicOpcode = u(184), basicHeader = u(188),
                basicSrc = u(192), basicMiid = u(196), basicPid = u(200), basicSize = u(204),
                basicParams = u(208), basicBytes = u(212),
                sendLastHeader = u(216), sendLastSrc = u(220), sendLastMiid = u(224), sendLastPid = u(228),
                sendLastSize = u(232), sendLastParams = u(236), sendSetcfgNonempty = u(240),
                sendMaxBytes = u(244),
                spfEntries = u(248), spfModEntries = u(252), spfEncInit = u(256), spfEncMiid = u(260),
                spfModMiid = u(264), spfModPid = u(268), spfModSize = u(272), linkSg = u(276),
                traceCount = u(280), trace = trace, spfSize = spfSize, spfHex = spfHex,
                asyncRc = w.getInt(4612), asyncNonzero = u(4616), asyncOk = u(4620),
                sendDstPort = u(4624), sendSrcDomain = u(4628), sendDstDomain = u(4632),
                sendClientData = u(4636), sendToken = u(4640),
                basicDstPort = u(4644), basicSrcDomain = u(4648), basicDstDomain = u(4652),
                basicClientData = u(4656), basicToken = u(4660), basicSignal = u(4664),
                basicCfgPort = u(4668),
            )
        }
    }
}
