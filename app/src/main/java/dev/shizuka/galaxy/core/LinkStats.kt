// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * The link as the aptX Adaptive encoder sees it, from its DSP log lines
 * (native/dsplog: "<monotonic seconds> <text>", newlines as " | ").
 *
 * - Bitrate: R2 split-TX (HQ 96 kHz): bytes of dispatched encoder packets over
 *   the last [WINDOW_S] seconds. R3 (Lossless): frame budget Size x Channels x
 *   8 / Interval. Non-split R2 (HQ 48/44.1 kHz, LL): falls back to the live
 *   SetBitRate target. All are encoder output, not over-the-air throughput.
 * - Level: R3 packet state STATE_ENCLEVEL_n, else br_level feedback.
 * - RSSI: DSP feedback raw RSSI while unlocked; controller raw RSSI (Qualcomm
 *   HCI OCF 0x3ff) fills in while the quality lock cuts the feedback link.
 * - LE Audio (aptX Adaptive 3.0 QLEA): [QleaLinkStats] takes the encoder's
 *   own messages; while it streams, its bitrate, level and the weaker
 *   earbud's controller RSSI (IMCL "imcl") are reported instead.
 *
 * Not thread-safe: the caller serialises [feed], [sample] and [toJson].
 */
class LinkStats(private val historySize: Int = 200) {
    data class Sample(val rssiDbm: Int?, val bitrateBps: Long?, val targetBps: Long?, val lostPerS: Double? = null)

    /** The LE Audio encoder's view, fed from the same reader. */
    val qlea = QleaLinkStats()

    private var context: String? = null
    private val packets = ArrayDeque<Pair<Double, Int>>()
    private var lastPacketS = Double.NaN
    private var frameBps: Long? = null
    private var frameS = Double.NaN
    var targetBps: Long? = null; private set
    private var targetS = Double.NaN
    var level: Int? = null; private set
    var levelSource: String? = null; private set
    var lossless: Boolean? = null; private set
    private var levelS = Double.NaN
    var rssiDbm: Int? = null; private set
    var controllerRssiDbm: Int? = null; private set
    /**
     * Set while the quality lock holds: the hook has cut the feedback link and
     * sends the encoder a fixed RSSI (-35 dBm) of its own, so DSP feedback RSSI
     * means nothing (controller RSSI is used instead when available).
     */
    var feedbackCut = false
    private var rssiS = Double.NaN
    private var controllerRssiS = Double.NaN
    private var wifi24: Boolean? = null
    private var qhs: Boolean? = null
    private var btLinks: Int? = null
    private var lastS = Double.NaN
    private val history = ArrayDeque<Sample>()

    /** Feeds one controller-read raw RSSI sample (e.g. Qualcomm HCI OCF 0x3ff). */
    fun feedControllerRssi(time: Double, dbm: Int) {
        if (!time.isFinite()) return
        lastS = if (lastS.isNaN()) time else maxOf(lastS, time)
        controllerRssiDbm = dbm
        controllerRssiS = time
    }

    /** Feeds one reader line. Returns false if it was not understood. */
    fun feed(line: String): Boolean {
        val space = line.indexOf(' ')
        val time = line.substring(0, maxOf(space, 0)).toDoubleOrNull()?.takeIf { it.isFinite() } ?: return false
        feed(time, line.substring(space + 1))
        return true
    }

    fun feed(time: Double, text: String) {
        if (!time.isFinite()) return
        lastS = if (lastS.isNaN()) time else maxOf(lastS, time)
        if (qlea.feed(time, text)) return
        // "f0a4:02:  ADSP:[AS]: ..." - the first field names the encoder instance.
        val ctx = CONTEXT.find(text)?.groupValues?.get(1)
        if (ctx != null && ctx != context) {
            context = ctx
            packets.clear()
            lastPacketS = Double.NaN
            frameBps = null
            frameS = Double.NaN
            targetBps = null
            targetS = Double.NaN
            level = null
            levelSource = null
            lossless = null
            levelS = Double.NaN
            rssiDbm = null
            rssiS = Double.NaN
        }
        if (text.contains("dispatching ")) {
            DISPATCH.find(text)?.let { m ->
                val len = m.groupValues[1].toIntOrNull()?.takeIf { it >= 0 } ?: return
                if (packets.isNotEmpty() && time < packets.last().first) return
                packets.addLast(time to len)
                lastPacketS = if (lastPacketS.isNaN()) time else maxOf(lastPacketS, time)
                while (packets.size > 1 && time - packets.first().first > WINDOW_S) packets.removeFirst()
                return
            }
        }
        if (text.contains("set to desired value")) {
            DESIRED.find(text)?.let { m ->
                m.groupValues[1].toLongOrNull()?.let { targetBps = it; targetS = time }
                return
            }
        }
        if (text.contains("Packet- #")) {
            STATE.find(text)?.let { m ->
                m.groupValues[1].toIntOrNull()?.let { lv ->
                    level = lv; lossless = m.groupValues[2].isNotEmpty()
                    levelSource = "encoder"; levelS = time
                }
            }
            val size = SIZE.find(text)?.groupValues?.get(1)?.toLongOrNull()
            val ch = CHANNELS.find(text)?.groupValues?.get(1)?.toLongOrNull()
            val interval = INTERVAL.find(text)?.groupValues?.get(1)?.toDoubleOrNull()
            if (size != null && size in 1L..1_000_000L && ch != null && ch in 1L..2L &&
                interval != null && interval.isFinite() && interval in 1.0..120.0
            ) {
                val bps = size.toDouble() * ch.toDouble() * 8_000.0 / interval
                if (bps.isFinite() && bps > 0.0 && bps <= Long.MAX_VALUE.toDouble()) {
                    frameBps = bps.toLong(); frameS = time
                }
            }
        }
        if (text.contains("br_level =")) {
            BR_LEVEL.find(text)?.let { m ->
                // R3 packet states are the encoder's own; feedback only fills in for R2.
                if (levelSource != "encoder" || !isFresh(time, levelS)) {
                    m.groupValues[1].toIntOrNull()?.let { lv ->
                        level = lv; lossless = null; levelSource = "feedback"; levelS = time
                    }
                }
                return
            }
        }
        if (text.contains("raw RSSI is")) {
            RSSI.find(text)?.let { m ->
                m.groupValues[1].toIntOrNull()?.let { rssiDbm = it; rssiS = time }
                return
            }
        }
        // R3 summary: "raw rssi- N" in dBm ("rssi-" is the smoothed value / 10); 0 = none received.
        if (text.contains("raw rssi- ")) R3_RSSI.find(text)?.let { m ->
            m.groupValues[1].toIntOrNull()?.takeIf { it != 0 }?.let { rssiDbm = it; rssiS = time }
        }
        if (text.contains("QHS- ")) R3_QHS.find(text)?.let { qhs = it.groupValues[1] != "0" }
        if (text.contains("Wifi 2.4 GHz- ")) R3_WIFI.find(text)?.let { wifi24 = it.groupValues[1] != "0" }
        if (text.contains("Wi-fi 2.4GHz is ")) WIFI.find(text)?.let { wifi24 = it.groupValues[1] != "0" }
        if (text.contains("QHS support is ")) QHS.find(text)?.let { qhs = it.groupValues[1] != "0" }
        if (text.contains("Number of BT links is ")) LINKS.find(text)?.let { m ->
            m.groupValues[1].toIntOrNull()?.let { btLinks = it }
            return
        }
    }

    /** Encoder output in bit/s, fresh values only. */
    fun bitrateBps(now: Double = lastS): Long? {
        if (qlea.active(now)) return qlea.effectiveBitrateBps(now)
        if (packets.size >= 2 && isFresh(now, lastPacketS)) {
            val span = packets.last().first - packets.first().first
            // Bytes after the first packet, over the time they took.
            if (span >= 0.3) {
                var bytes = 0.0
                for (i in 1 until packets.size) bytes += packets[i].second
                val bps = bytes * 8.0 / span
                if (bps.isFinite() && bps >= 0.0 && bps <= Long.MAX_VALUE.toDouble()) return bps.toLong()
            }
        }
        frameBps.takeIf { isFresh(now, frameS) }?.let { return it }
        // Non-split R2 (e.g. HQ 48 kHz, LL 48/44.1 kHz) does not log Left/Right
        // packet dispatch; fall back to the encoder's live SetBitRate target.
        return targetBps.takeIf { isFresh(now, targetS) }
    }

    /** Whether the encoder logged anything recently (i.e. audio is streaming). */
    fun active(now: Double = lastS) = qlea.active(now) ||
        isFresh(now, lastPacketS) || isFresh(now, frameS) || isFresh(now, targetS)

    private fun effectiveRssi(now: Double, streaming: Boolean): Pair<Int, String>? {
        if (streaming && qlea.active(now)) qlea.minRssiDbm(now)?.let { return it to "imcl" }
        if (streaming && !feedbackCut && rssiDbm != null && isFresh(now, rssiS)) {
            return rssiDbm!! to "feedback"
        }
        if (controllerRssiDbm != null && isFresh(now, controllerRssiS)) {
            return controllerRssiDbm!! to "controller"
        }
        return null
    }

    /** Whether the A2DP encoder/feedback level is fresh at [now]. */
    fun a2dpLevelFresh(now: Double = lastS): Boolean = isFresh(now, levelS)

    /** Latest controller-read raw RSSI if fresh, regardless of aptX encoder activity. */
    fun latestControllerRssi(now: Double = lastS): Int? =
        controllerRssiDbm?.takeIf { isFresh(now, controllerRssiS) }

    /** Appends one history point (call at the graph sample cadence). */
    fun sample(now: Double = lastS) {
        val streaming = active(now)
        val rssi = if (streaming) effectiveRssi(now, streaming)?.first else null
        val le = qlea.active(now)
        val lost = if (le) {
            val l0 = qlea.lostPerSecond(0, now)
            val l1 = qlea.lostPerSecond(1, now)
            if (l0 == null && l1 == null) null else (l0 ?: 0.0) + (l1 ?: 0.0)
        } else null
        history.addLast(Sample(
            rssi,
            bitrateBps(now).takeIf { streaming },
            if (le) qlea.bitrateBps.takeIf { streaming } else targetBps.takeIf { streaming && isFresh(now, targetS) },
            lost,
        ))
        while (history.size > historySize) history.removeFirst()
    }

    fun clearHistory() = history.clear()

    fun toJson(now: Double = lastS): JSONObject {
        val streaming = active(now)
        fun <T> fresh(v: T?, at: Double) = if (v != null && streaming && isFresh(now, at)) v else JSONObject.NULL
        val rssi = if (streaming) effectiveRssi(now, streaming) else null
        val le = qlea.active(now)
        val rssiArr = JSONArray()
        val brArr = JSONArray()
        val tgtArr = JSONArray()
        val lostArr = JSONArray()
        for (s in history) {
            rssiArr.put(s.rssiDbm ?: JSONObject.NULL)
            brArr.put(s.bitrateBps?.let { it / 1000 } ?: JSONObject.NULL)
            tgtArr.put(s.targetBps?.let { it / 1000 } ?: JSONObject.NULL)
            lostArr.put(s.lostPerS?.let { Math.round(it * 10) / 10.0 } ?: JSONObject.NULL)
        }
        return JSONObject()
            .put("active", streaming)
            .put("codec", if (le) "qlea" else if (streaming) "a2dp" else JSONObject.NULL)
            .put("bitrate_bps", bitrateBps(now) ?: JSONObject.NULL)
            .put("target_bps", if (le) qlea.bitrateBps ?: JSONObject.NULL else fresh(targetBps, targetS))
            .put("level", if (le) qlea.level ?: JSONObject.NULL else fresh(level, levelS))
            .put("level_source", if (le) (if (qlea.level != null) "encoder" else JSONObject.NULL) else fresh(levelSource, levelS))
            .put("lossless", if (le) qlea.lossless ?: JSONObject.NULL else fresh(lossless, levelS))
            .put("rssi_dbm", rssi?.first ?: JSONObject.NULL)
            .put("rssi_source", rssi?.second ?: JSONObject.NULL)
            .put("feedback_cut", feedbackCut && !le)
            .put("wifi_24ghz", (if (le) qlea.wifi24 else wifi24) ?: JSONObject.NULL)
            .put("qhs", if (le) qlea.qhsLevel?.let { it > 0 } ?: JSONObject.NULL else qhs ?: JSONObject.NULL)
            .put("bt_links", if (le) JSONObject.NULL else btLinks ?: JSONObject.NULL)
            .put("qlea", if (le) qlea.toJson(now) else JSONObject.NULL)
            .put("history", JSONObject()
                .put("rssi_dbm", rssiArr)
                .put("bitrate_kbps", brArr)
                .put("target_kbps", tgtArr)
                .put("lost_per_s", lostArr))
    }

    companion object {
        const val WINDOW_S = 0.75
        const val FRESH_S = 3.0
        private val CONTEXT = Regex("^([0-9a-f]{4}):[0-9a-f]{2}:")
        private val DISPATCH = Regex("dispatching (?:Left|Right) Enc pkt #\\d+ .*actual_data_len = (\\d+)")
        private val DESIRED = Regex("set to desired value\\s+(\\d+)")
        private val STATE = Regex("HQ State- STATE_ENCLEVEL_([0-5])(_LOSSLESS)?")
        private val SIZE = Regex("Size- (\\d+)")
        private val CHANNELS = Regex("Channels- (\\d+)")
        private val INTERVAL = Regex("Interval- ([0-9]+(?:\\.[0-9]+)?)")
        private val BR_LEVEL = Regex("br_level =\\s+(\\d+)")
        private val RSSI = Regex("the raw RSSI is\\s+(-?\\d+)")
        private val WIFI = Regex("Wi-fi 2\\.4GHz is (\\d+)")
        private val QHS = Regex("QHS support is (\\d+)")
        private val R3_WIFI = Regex("Wifi 2\\.4 GHz- (\\d+)")
        private val R3_RSSI = Regex("raw rssi- (-?\\d+)")
        private val R3_QHS = Regex("(?:^|\\| )QHS- ([01])")
        private val LINKS = Regex("Number of BT links is (\\d+)")
    }
}

internal fun isFresh(now: Double, at: Double): Boolean =
    now.isFinite() && at.isFinite() && (now - at) in -0.05..LinkStats.FRESH_S
