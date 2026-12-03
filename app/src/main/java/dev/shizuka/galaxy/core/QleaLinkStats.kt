// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * The LE Audio link as the aptX Adaptive 3.0 QLEA encoder sees it, from its
 * DSP log (native/dsplog passes each summary field at most every 100 ms).
 *
 * With the stock QLEA graph (usecaseKvManager.xml fix) the Bluetooth
 * controller feeds the encoder over IMCL: LE_ISO_LINK_QUALITY (sideband 0x15)
 * carries per-earbud RSSI and cumulative flushed / unacked / retransmitted
 * packet counts. The encoder logs them as:
 *
 * - "stream 0 rssi [ 0 ] is -40, stream 1 rssi [ 1 ] is -41, MIN is -41"
 * - "New Packet Stats for Channel [n] flushed_pkt_cnt=N, unacked_pkt_cnt=N"
 *   (cumulative per CIS; a flushed packet never reached that earbud)
 * - "WC LongPER is left x, LongPER is right y" (long-term retransmit %)
 *
 * and its own state as "Encoding State- STATE_ENCLEVEL_HQ5_LOSSLESS (n packets)",
 * "Bit rate- 1740000 (1740 kbps)", "QHS- 5", "Payload size- 1632", ...
 * Channel 0 is the left earbud.
 *
 * Not thread-safe: [LinkStats] serialises access.
 */
class QleaLinkStats {
    private var context: String? = null
    private var lastS = Double.NaN
    var state: String? = null; private set
    var profile: String? = null; private set
    var level: Int? = null; private set
    private var stateLossless: Boolean? = null
    /** aptX Adaptive LE Lossless is 48 kHz only; 96 kHz is always lossy even at QHS 4/5. */
    val lossless: Boolean?
        get() = stateLossless?.let { it && (sampleRateHz == null || sampleRateHz!! <= 48000) }
    var bitrateBps: Long? = null; private set
    var payloadBytes: Int? = null; private set
    var qhsLevel: Int? = null; private set
    var bn: Int? = null; private set
    var sampleRateHz: Int? = null; private set
    var rssiAvgDbm: Double? = null; private set
    var wifi24: Boolean? = null; private set
    private val ears = Array(2) { Ear() }
    private var rssiS = Double.NaN
    private var perS = Double.NaN
    private val txChunks = ArrayDeque<TxChunk>()
    private var lastTxS = Double.NaN

    private data class TxChunk(val time: Double, val bytes: Long, val frames: Int)

    private class Ear {
        var rssiDbm: Int? = null
        var retransmitPct: Double? = null
        var lastCount: Long? = null
        var total = 0L
        val counts = ArrayDeque<Pair<Double, Long>>() // (time, running total)
    }

    /** Feeds one message; returns false if it is not a QLEA encoder message. */
    fun feed(time: Double, text: String): Boolean {
        if (text.startsWith("SHZ_QLEA_TX ")) {
            TX_SUMMARY.find(text)?.let { m ->
                val bytes = m.groupValues[1].toLong()
                val frames = m.groupValues[2].toInt()
                txChunks.addLast(TxChunk(time, bytes, frames))
                lastTxS = time
                while (txChunks.size > 2 && time - txChunks.first().time > TX_WINDOW_S) txChunks.removeFirst()
            }
            return true
        }
        val qIdx = text.indexOf("QLEA: ")
        if (qIdx < 0 && !text.contains("SPF_AX3_BLE_ENC: ") && !text.contains("ax3ble_")) return false
        val ctx = CONTEXT.find(text)?.groupValues?.get(1)
        if (ctx != null && ctx != context) {
            // A new encoder instance: its counters start again from zero.
            if (context != null) reset()
            context = ctx
        }
        lastS = time
        if (qIdx >= 0) {
            val after = qIdx + 6
            if (after < text.length) {
                when (text[after]) {
                    'E' -> STATE.find(text, qIdx)?.let { m ->
                        val name = m.groupValues[1]
                        state = name
                        level = HQ.find(name)?.groupValues?.get(1)?.toIntOrNull()
                        stateLossless = name.contains("LOSSLESS")
                    }
                    'P' -> {
                        PROFILE.find(text, qIdx)?.let { profile = it.groupValues[1] }
                            ?: PAYLOAD.find(text, qIdx)?.let { payloadBytes = it.groupValues[1].toInt() }
                    }
                    'B' -> {
                        BITRATE.find(text, qIdx)?.let { bitrateBps = it.groupValues[1].toLong() }
                            ?: BN.find(text, qIdx)?.let { bn = it.groupValues[1].toInt() }
                    }
                    'Q' -> QHS.find(text, qIdx)?.let { qhsLevel = it.groupValues[1].toInt() }
                    'N' -> {
                        RATE.find(text, qIdx)?.let { sampleRateHz = it.groupValues[1].toInt() }
                            ?: PACKETS.find(text, qIdx)?.let { m ->
                                val ch = m.groupValues[1].toInt()
                                if (ch in 0..1) count(ears[ch], time, m.groupValues[2].toLong())
                            }
                    }
                    'R' -> RSSI_AVG.find(text, qIdx)?.let { rssiAvgDbm = it.groupValues[1].toDoubleOrNull() }
                    'W' -> WIFI.find(text, qIdx)?.let { wifi24 = it.groupValues[1] != "0" }
                }
            }
        } else if (text.contains("stream 0 rssi")) {
            EAR_RSSI.find(text)?.let { m ->
                ears[0].rssiDbm = m.groupValues[1].toInt()
                ears[1].rssiDbm = m.groupValues[2].toInt()
                rssiS = time
            }
        } else if (text.contains("WC LongPER")) {
            PER.find(text)?.let { m ->
                ears[0].retransmitPct = m.groupValues[1].toDoubleOrNull()
                ears[1].retransmitPct = m.groupValues[2].toDoubleOrNull()
                perS = time
            }
        }
        return true
    }

    private fun count(ear: Ear, time: Double, flushed: Long) {
        val prev = ear.lastCount
        // The counter restarts with each CIS; a drop means a new one began at 0.
        val delta = when {
            prev == null -> 0L
            flushed >= prev -> flushed - prev
            else -> flushed
        }
        ear.lastCount = flushed
        ear.total += delta
        ear.counts.addLast(time to ear.total)
        while (ear.counts.size > 2 && time - ear.counts.first().first > LOSS_WINDOW_S) ear.counts.removeFirst()
    }

    private fun reset() {
        state = null; profile = null; level = null; stateLossless = null; bitrateBps = null; payloadBytes = null
        qhsLevel = null; bn = null; sampleRateHz = null; rssiAvgDbm = null; wifi24 = null
        for (e in ears) { e.rssiDbm = null; e.retransmitPct = null; e.lastCount = null; e.total = 0; e.counts.clear() }
        rssiS = Double.NaN; perS = Double.NaN
        txChunks.clear(); lastTxS = Double.NaN
    }

    /**
     * Effective bitrate in bit/s: measured from actual per-frame encoder output
     * bytes (SHZ_QLEA_TX over [LinkStats.WINDOW_S]) and adjusted for flushed
     * PDUs reported by the controller over IMCL. Falls back to the nominal
     * state-machine bitrate until a full measurement window is ready.
     */
    fun effectiveBitrateBps(now: Double = lastS): Long? {
        if (txChunks.size >= 2 && !lastTxS.isNaN() && now - lastTxS <= LinkStats.FRESH_S) {
            val span = txChunks.last().time - txChunks.first().time
            if (span >= 0.3) {
                var bytes = 0L
                var frames = 0
                for (i in 1 until txChunks.size) {
                    bytes += txChunks[i].bytes
                    frames += txChunks[i].frames
                }
                val rawBps = bytes * 8.0 / span
                val lostPerS = listOfNotNull(lostPerSecond(0, now), lostPerSecond(1, now))
                    .takeIf { it.isNotEmpty() }?.sum() ?: 0.0
                val effectiveBn = bn ?: if ((qhsLevel ?: 5) >= 4) 2 else 1
                val totalPduPerS = frames * 2.0 * effectiveBn / span
                val delivery = if (totalPduPerS > 0.0 && lostPerS > 0.0) {
                    (1.0 - lostPerS / totalPduPerS).coerceIn(0.0, 1.0)
                } else 1.0
                return (rawBps * delivery).toLong()
            }
        }
        return bitrateBps
    }

    /** Whether the encoder logged a state recently (i.e. aptX Adaptive LE is streaming). */
    fun active(now: Double) = !lastS.isNaN() && now - lastS <= LinkStats.FRESH_S && state != null

    /** The weaker earbud's raw RSSI from the controller, if fresh. */
    fun minRssiDbm(now: Double): Int? {
        if (rssiS.isNaN() || now - rssiS > LinkStats.FRESH_S) return null
        return ears.mapNotNull { it.rssiDbm }.minOrNull()
    }

    /** Packets per second the controller flushed for earbud [ch] over the last [LOSS_WINDOW_S]. */
    fun lostPerSecond(ch: Int, now: Double): Double? {
        val c = ears[ch].counts
        if (c.size < 2 || now - c.last().first > LinkStats.FRESH_S) return null
        val span = c.last().first - c.first().first
        if (span < 0.5) return null
        return (c.last().second - c.first().second) / span
    }

    /** Flushed packets of both earbuds since observation began (or the stream restarted). */
    fun lostTotal(): Long = ears.sumOf { it.total }

    fun toJson(now: Double): JSONObject {
        val rssiFresh = !rssiS.isNaN() && now - rssiS <= LinkStats.FRESH_S
        val perFresh = !perS.isNaN() && now - perS <= LinkStats.FRESH_S
        return JSONObject()
            .put("state", state ?: JSONObject.NULL)
            .put("profile", profile ?: JSONObject.NULL)
            .put("qhs_level", qhsLevel ?: JSONObject.NULL)
            .put("payload_bytes", payloadBytes ?: JSONObject.NULL)
            .put("sample_rate_hz", sampleRateHz ?: JSONObject.NULL)
            .put("rssi_avg_dbm", rssiAvgDbm?.let { Math.round(it * 10) / 10.0 } ?: JSONObject.NULL)
            .put("lost_total", lostTotal())
            .put("ears", JSONArray(ears.indices.map { i ->
                val e = ears[i]
                JSONObject()
                    .put("rssi_dbm", e.rssiDbm.takeIf { rssiFresh } ?: JSONObject.NULL)
                    .put("retransmit_pct", e.retransmitPct.takeIf { perFresh }?.let { Math.round(it * 10) / 10.0 } ?: JSONObject.NULL)
                    .put("lost_per_s", lostPerSecond(i, now)?.let { Math.round(it * 10) / 10.0 } ?: JSONObject.NULL)
                    .put("lost_total", e.total)
            }))
    }

    companion object {
        const val LOSS_WINDOW_S = 2.0
        const val TX_WINDOW_S = 1.5
        private val CONTEXT = Regex("^([0-9a-f]+):[0-9a-f]{2}:")
        private val STATE = Regex("QLEA: Encoding State- STATE_ENCLEVEL_([A-Z0-9_]+)")
        private val PROFILE = Regex("QLEA: Profile- ([A-Z0-9_]+)")
        private val HQ = Regex("HQ(\\d+)")
        private val BITRATE = Regex("QLEA: Bit rate- (\\d+)")
        private val PAYLOAD = Regex("QLEA: Payload size- (\\d+)")
        private val QHS = Regex("QLEA: QHS- (\\d+)")
        private val BN = Regex("QLEA: BN- (\\d+)")
        private val TX_SUMMARY = Regex("^SHZ_QLEA_TX bytes=(\\d+) frames=(\\d+)")
        private val RATE = Regex("QLEA: Negotiated sample rate- (\\d+)")
        private val RSSI_AVG = Regex("QLEA: RSSI level- (-?[0-9.]+)")
        private val WIFI = Regex("QLEA: Wifi 2\\.4 GHz active- (\\d)")
        private val EAR_RSSI = Regex("stream 0 rssi \\[ 0 \\] is (-?\\d+), stream 1 rssi \\[ 1 \\] is (-?\\d+)")
        private val PER = Regex("WC LongPER is left (-?[0-9.]+), LongPER is right (-?[0-9.]+)")
        private val PACKETS = Regex("Packet Stats for Channel \\[(\\d)\\] flushed_pkt_cnt=(\\d+)")
    }
}
