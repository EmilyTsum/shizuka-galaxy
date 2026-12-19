// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.core

import kotlin.math.abs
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
        get() = stateLossless?.let { if (!it) false else sampleRateHz?.let { sr -> sr <= 48000 } }
    var bitrateBps: Long? = null; private set
    var payloadBytes: Int? = null; private set
    var qhsLevel: Int? = null; private set
    var bn: Int? = null; private set
    var ft: Int? = null; private set
    var sampleRateHz: Int? = null; private set
    var rssiAvgDbm: Double? = null; private set
    var wifi24: Boolean? = null; private set
    private val ears = Array(2) { Ear() }
    private var rssiS = Double.NaN
    private var perS = Double.NaN
    private val txChunks = ArrayDeque<TxChunk>()
    private var lastTxS = Double.NaN

    private data class TxChunk(val time: Double, val bytes: Long, val frames: Int, val bn: Int)

    private class Ear {
        var rssiDbm: Int? = null
        var retransmitPct: Double? = null
        var lastCount: Long? = null
        var total = 0L
        val counts = ArrayDeque<Pair<Double, Long>>() // (time, running total)
        var lastUnacked: Long? = null
        var unackedTotal = 0L
        val unackedCounts = ArrayDeque<Pair<Double, Long>>() // (time, running total)
    }

    /** Feeds one message; returns false if it is not a QLEA encoder message. */
    fun feed(time: Double, text: String): Boolean {
        if (!time.isFinite()) return false
        if (text.startsWith("SHZ_QLEA_TX ")) {
            TX_SUMMARY.find(text)?.let { m ->
                val bytes = m.groupValues[1].toLongOrNull()?.takeIf { it >= 0 } ?: return true
                val frames = m.groupValues[2].toIntOrNull()?.takeIf { it >= 0 } ?: return true
                if (txChunks.isNotEmpty() && (time < txChunks.last().time || time - txChunks.last().time > TX_GAP_RESET_S)) {
                    txChunks.clear()
                }
                val curBn = bn ?: if ((qhsLevel ?: 5) >= 4) 2 else 1
                txChunks.addLast(TxChunk(time, bytes, frames, curBn))
                lastTxS = time
                while (txChunks.size > 1 && time - txChunks.first().time > TX_WINDOW_S) txChunks.removeFirst()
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
        if (!lastS.isNaN() && (time - lastS > STALE_GAP_RESET_S || time < lastS)) {
            for (e in ears) {
                e.lastCount = null
                e.counts.clear()
                e.lastUnacked = null
                e.unackedCounts.clear()
            }
            txChunks.clear()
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
                            ?: PAYLOAD.find(text, qIdx)?.let { m ->
                                m.groupValues[1].toIntOrNull()?.let { payloadBytes = it }
                            }
                    }
                    'B' -> {
                        BITRATE.find(text, qIdx)?.let { m ->
                            m.groupValues[1].toLongOrNull()?.let { bitrateBps = it }
                        } ?: BN.find(text, qIdx)?.let { m ->
                            m.groupValues[1].toIntOrNull()?.let { bn = it }
                        }
                    }
                    'Q' -> QHS.find(text, qIdx)?.let { m ->
                        m.groupValues[1].toIntOrNull()?.let { qhsLevel = it }
                    }
                    'F' -> FT.find(text, qIdx)?.let { m ->
                        m.groupValues[1].toIntOrNull()?.let { ft = it }
                    }
                    'N' -> {
                        RATE.find(text, qIdx)?.let { m ->
                            m.groupValues[1].toIntOrNull()?.let { sampleRateHz = it }
                        } ?: PACKETS.find(text, qIdx)?.let { m ->
                            val ch = m.groupValues[1].toIntOrNull()
                            val flushed = m.groupValues[2].toLongOrNull()
                            val unacked = m.groupValues[3].toLongOrNull()
                            if (ch != null && ch in 0..1) {
                                val ear = ears[ch]
                                if (flushed != null && flushed >= 0L) {
                                    count(ear.counts, ear.lastCount, ear.total, time, flushed) { last, total ->
                                        ear.lastCount = last
                                        ear.total = total
                                    }
                                }
                                if (unacked != null && unacked >= 0L) {
                                    count(ear.unackedCounts, ear.lastUnacked, ear.unackedTotal, time, unacked) { last, total ->
                                        ear.lastUnacked = last
                                        ear.unackedTotal = total
                                    }
                                }
                            }
                        }
                    }
                    'R' -> RSSI_AVG.find(text, qIdx)?.let { m ->
                        m.groupValues[1].toDoubleOrNull()?.takeIf { it.isFinite() }?.let { rssiAvgDbm = it }
                    }
                    'W' -> WIFI.find(text, qIdx)?.let { wifi24 = it.groupValues[1] != "0" }
                }
            }
        } else if (text.contains("stream 0 rssi")) {
            EAR_RSSI.find(text)?.let { m ->
                val r0 = m.groupValues[1].toIntOrNull()
                val r1 = m.groupValues[2].toIntOrNull()
                if (r0 != null && r1 != null) {
                    ears[0].rssiDbm = r0
                    ears[1].rssiDbm = r1
                    rssiS = time
                }
            }
        } else if (text.contains("WC LongPER")) {
            PER.find(text)?.let { m ->
                ears[0].retransmitPct = m.groupValues[1].toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }
                ears[1].retransmitPct = m.groupValues[2].toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }
                perS = time
            }
        }
        return true
    }

    private fun count(
        counts: ArrayDeque<Pair<Double, Long>>,
        prev: Long?,
        runningTotal: Long,
        time: Double,
        value: Long,
        update: (Long, Long) -> Unit,
    ) {
        if (counts.isNotEmpty() && time < counts.last().first) return
        // The counter restarts with each CIS; a drop means a new CIS began at 0,
        // so clear the sliding window to avoid mixing pre- and post-restart rates.
        val dropped = prev != null && value < prev
        val delta = when {
            prev == null -> 0L
            dropped -> value
            else -> value - prev
        }
        val nextTotal = runningTotal + delta
        update(value, nextTotal)
        if (dropped) counts.clear()
        counts.addLast(time to nextTotal)
        while (counts.size > 1 && time - counts.first().first > LOSS_WINDOW_S) counts.removeFirst()
    }

    /** Clears sliding rate windows and per-ear freshness after an explicit LE stream reopen so stale pre-restart telemetry cannot skew post-restart checks. */
    fun onStreamRestart() {
        for (e in ears) {
            e.rssiDbm = null
            e.retransmitPct = null
            e.lastCount = null
            e.total = 0
            e.counts.clear()
            e.lastUnacked = null
            e.unackedTotal = 0
            e.unackedCounts.clear()
        }
        rssiS = Double.NaN
        perS = Double.NaN
        ft = null
        txChunks.clear()
        lastTxS = Double.NaN
    }

    private fun reset() {
        lastS = Double.NaN
        state = null; profile = null; level = null; stateLossless = null; bitrateBps = null; payloadBytes = null
        qhsLevel = null; bn = null; ft = null; sampleRateHz = null; rssiAvgDbm = null; wifi24 = null
        for (e in ears) {
            e.rssiDbm = null; e.retransmitPct = null
            e.lastCount = null; e.total = 0; e.counts.clear()
            e.lastUnacked = null; e.unackedTotal = 0; e.unackedCounts.clear()
        }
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
        if (txChunks.size >= 2 && isFresh(now, lastTxS)) {
            val span = txChunks.last().time - txChunks.first().time
            if (span >= 0.3) {
                var bytes = 0.0
                var pdus = 0.0
                for (i in 1 until txChunks.size) {
                    val c = txChunks[i]
                    bytes += c.bytes
                    pdus += c.frames * 2.0 * c.bn
                }
                val rawBps = bytes * 8.0 / span
                val lostPerS = listOfNotNull(lostPerSecond(0, now), lostPerSecond(1, now))
                    .takeIf { it.isNotEmpty() }?.sum() ?: 0.0
                val totalPduPerS = pdus / span
                val delivery = if (totalPduPerS > 0.0 && lostPerS > 0.0) {
                    (1.0 - lostPerS / totalPduPerS).coerceIn(0.0, 1.0)
                } else 1.0
                val effective = rawBps * delivery
                if (effective.isFinite() && effective >= 0.0 && effective <= Long.MAX_VALUE.toDouble()) {
                    return effective.toLong()
                }
            }
        }
        return bitrateBps.takeIf { isFresh(now, lastS) }
    }

    /** Whether the encoder logged a state recently (i.e. aptX Adaptive LE is streaming). */
    fun active(now: Double) = isFresh(now, lastS) && state != null

    /** The weaker earbud's raw RSSI from the controller, if fresh. */
    fun minRssiDbm(now: Double): Int? {
        if (!isFresh(now, rssiS)) return null
        return ears.mapNotNull { it.rssiDbm }.minOrNull()
    }

    private fun ratePerSecond(c: ArrayDeque<Pair<Double, Long>>, now: Double): Double? {
        if (c.size < 2 || !isFresh(now, c.last().first)) return null
        val span = c.last().first - c.first().first
        if (span < 0.5) return null
        return (c.last().second - c.first().second) / span
    }

    /** Packets per second the controller flushed for earbud [ch] over the last [LOSS_WINDOW_S]. */
    fun lostPerSecond(ch: Int, now: Double): Double? =
        if (ch in ears.indices) ratePerSecond(ears[ch].counts, now) else null

    /** Unacked packets per second reported for earbud [ch] over the last [LOSS_WINDOW_S]. */
    fun unackedPerSecond(ch: Int, now: Double): Double? =
        if (ch in ears.indices) ratePerSecond(ears[ch].unackedCounts, now) else null

    /** Absolute flush-rate difference between Channel 0 (left) and Channel 1 (right), in pkt/s. */
    fun lostImbalancePerSecond(now: Double = lastS): Double? {
        val l0 = lostPerSecond(0, now) ?: return null
        val l1 = lostPerSecond(1, now) ?: return null
        return abs(l0 - l1)
    }

    /**
     * True when one earbud's CIS is flushing heavily while the other is clean,
     * a signature of asymmetric L/R TWM desync.
     */
    fun asymmetricFlush(now: Double = lastS): Boolean {
        val c0 = ears[0].counts
        val c1 = ears[1].counts
        if (c0.size < 2 || c1.size < 2) return false
        if (c0.last().first - c0.first().first < ASYMMETRIC_MIN_SPAN_S ||
            c1.last().first - c1.first().first < ASYMMETRIC_MIN_SPAN_S
        ) return false
        val l0 = lostPerSecond(0, now) ?: return false
        val l1 = lostPerSecond(1, now) ?: return false
        val hi = maxOf(l0, l1)
        val lo = minOf(l0, l1)
        return hi >= ASYMMETRIC_FLUSH_MIN_PKT_S && (lo < 1.0 || hi / lo >= ASYMMETRIC_FLUSH_RATIO)
    }

    /** Flushed packets of both earbuds since observation began (or the stream restarted). */
    fun lostTotal(): Long = ears.sumOf { it.total }

    /** Unacked packets of both earbuds since observation began (or the stream restarted). */
    fun unackedTotal(): Long = ears.sumOf { it.unackedTotal }

    /** Fresh bilateral health snapshot for bad-CIS-anchor detection, or null when inactive. */
    fun healthSnapshot(now: Double): QleaHealthSnapshot? {
        if (!active(now)) return null
        val rssiFresh = isFresh(now, rssiS)
        val perFresh = isFresh(now, perS)
        fun ear(i: Int): QleaEarHealth = QleaEarHealth(
            rssiDbm = ears[i].rssiDbm.takeIf { rssiFresh },
            retransmitPct = ears[i].retransmitPct.takeIf { perFresh },
            lostPerS = lostPerSecond(i, now),
            unackedPerS = unackedPerSecond(i, now),
        )
        return QleaHealthSnapshot(ear(0), ear(1))
    }

    fun toJson(now: Double): JSONObject {
        val rssiFresh = isFresh(now, rssiS)
        val perFresh = isFresh(now, perS)
        return JSONObject()
            .put("state", state ?: JSONObject.NULL)
            .put("profile", profile ?: JSONObject.NULL)
            .put("qhs_level", qhsLevel ?: JSONObject.NULL)
            .put("bn", bn ?: JSONObject.NULL)
            .put("ft", ft ?: JSONObject.NULL)
            .put("payload_bytes", payloadBytes ?: JSONObject.NULL)
            .put("sample_rate_hz", sampleRateHz ?: JSONObject.NULL)
            .put("rssi_avg_dbm", rssiAvgDbm?.let { Math.round(it * 10) / 10.0 } ?: JSONObject.NULL)
            .put("lost_total", lostTotal())
            .put("unacked_total", unackedTotal())
            .put("lost_asymmetric", asymmetricFlush(now))
            .put("lost_imbalance_per_s", lostImbalancePerSecond(now)?.let { Math.round(it * 10) / 10.0 } ?: JSONObject.NULL)
            .put("ears", JSONArray(ears.indices.map { i ->
                val e = ears[i]
                JSONObject()
                    .put("rssi_dbm", e.rssiDbm.takeIf { rssiFresh } ?: JSONObject.NULL)
                    .put("retransmit_pct", e.retransmitPct.takeIf { perFresh }?.let { Math.round(it * 10) / 10.0 } ?: JSONObject.NULL)
                    .put("lost_per_s", lostPerSecond(i, now)?.let { Math.round(it * 10) / 10.0 } ?: JSONObject.NULL)
                    .put("lost_total", e.total)
                    .put("unacked_per_s", unackedPerSecond(i, now)?.let { Math.round(it * 100) / 100.0 } ?: JSONObject.NULL)
                    .put("unacked_total", e.unackedTotal)
            }))
    }

    companion object {
        const val LOSS_WINDOW_S = 2.0
        const val TX_WINDOW_S = 2.0
        const val TX_GAP_RESET_S = 0.5
        private const val STALE_GAP_RESET_S = 5.0
        private const val ASYMMETRIC_MIN_SPAN_S = 1.0
        private const val ASYMMETRIC_FLUSH_MIN_PKT_S = 5.0
        private const val ASYMMETRIC_FLUSH_RATIO = 3.0
        private val CONTEXT = Regex("^([0-9a-f]+):[0-9a-f]{2}:")
        private val STATE = Regex("QLEA: Encoding State- STATE_ENCLEVEL_([A-Z0-9_]+)")
        private val PROFILE = Regex("QLEA: Profile- ([A-Z0-9_]+)")
        private val HQ = Regex("HQ(\\d+)")
        private val BITRATE = Regex("QLEA: Bit rate- (\\d+)")
        private val PAYLOAD = Regex("QLEA: Payload size- (\\d+)")
        private val QHS = Regex("QLEA: QHS- (\\d+)")
        private val BN = Regex("QLEA: BN- (\\d+)")
        private val FT = Regex("QLEA: FT- (\\d+)")
        private val TX_SUMMARY = Regex("^SHZ_QLEA_TX bytes=(\\d+) frames=(\\d+)")
        private val RATE = Regex("QLEA: Negotiated sample rate- (\\d+)")
        private val RSSI_AVG = Regex("QLEA: RSSI level- (-?[0-9.]+)")
        private val WIFI = Regex("QLEA: Wifi 2\\.4 GHz active- (\\d)")
        private val EAR_RSSI = Regex("stream 0 rssi \\[ 0 \\] is (-?\\d+), stream 1 rssi \\[ 1 \\] is (-?\\d+)")
        private val PER = Regex("WC LongPER is left (-?[0-9.]+), LongPER is right (-?[0-9.]+)")
        private val PACKETS = Regex("Packet Stats for Channel \\[(\\d)\\] flushed_pkt_cnt=(\\d+)(?:,\\s*unacked_pkt_cnt=(\\d+))?")
    }
}
