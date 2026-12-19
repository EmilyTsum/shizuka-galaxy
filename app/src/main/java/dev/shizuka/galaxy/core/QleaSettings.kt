// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.core

import java.util.Locale
import org.json.JSONObject

/** LE Audio Media scenario codec priority for QLEA. */
enum class QleaPriority(val key: String) {
    /** 48 kHz Lossless 24-bit first, then 96 kHz HQ, then LC3 fallback. */
    LOSSLESS_48("48k"),
    /** 96 kHz HQ first, then 48 kHz Lossless 24-bit, then LC3 fallback. */
    HQ_96("96k"),
    /** Game mode: LC3 7.5 ms / 330.7 kbps low-latency (~14 ms transport via 0x2063 CIG Test, FT=2). */
    LC3_LL("lc3_ll"),
    /** Stock LC3 first (bypasses QLEA hooks for A/B comparison). */
    LC3("lc3");

    /** True when aptX Adaptive LE (QLEA) DSP encoder is expected. */
    val isAptx: Boolean get() = this == LOSSLESS_48 || this == HQ_96

    /** True for low-latency / game mode (LC3 7.5 ms LL). */
    val isLowLatency: Boolean get() = this == LC3_LL

    /** True when aptxble-config.cfg DSP configuration applies to this priority mode. */
    val needsDspConfig: Boolean get() = isAptx

    companion object {
        fun parse(s: String?): QleaPriority? =
            s?.lowercase(Locale.ROOT)?.let { k ->
                if (k == "aptx_ll") LC3_LL else entries.firstOrNull { it.key == k }
            }
    }
}

/**
 * aptX Adaptive LE quality: the QHS levels the DSP encoder may use, written to
 * /data/vendor/audio_dsp/aptxble-config.cfg and read at each CreateEncoder.
 * The encoder state follows the QHS level (HQ3 … HQ6_LOSSLESS; Lossless at 48 kHz
 * from QHS 4). [minQhs] = [maxQhs] locks it, the LE counterpart of the quality lock.
 *
 * Checked on the SM-S931Z with the Air6 Pro: [AUTO5] sets `max_qhs=5` with no
 * `min_qhs` or `force_qhs`, so the encoder starts at QHS 3 and adapts cleanly up
 * to QHS 5 (1,740 kbps) without forcing QHS 5 on ISO event 0. [LOCK6] locks at
 * QHS 6 (with tuned controller NVM Max_PDU=856 for zero-loss 1,826 kbps).
 *
 * `spf-aptx-adaptive3-ble-enc.so.1`'s `read_simple_config` uses `strtok` without
 * stripping spaces, so every entry must use strict `Key=Value` with zero spaces
 * around `=`. `global_settings.dynamic_ft=0` is emitted because `dynamic_ft=1`
 * is a no-op for lossless states and leaves `ft_hold_ms=0`, blocking HQ4 -> HQ5.
 */
enum class QleaQuality(val key: String, val minQhs: Int?, val maxQhs: Int, val startQhs: Int?, private val legacy: String? = null) {
    /** Adapts up to QHS 6 (2.1 Mbps), stepping down when the link reports losses. */
    AUTO6("auto6", null, 6, null, legacy = "qhs6_adaptive"),
    /** Starts in HQ5_LOSSLESS (min_qhs=5) and adapts smoothly HQ5_LOSSLESS <-> HQ6_LOSSLESS without QHS4->QHS5 glitches. */
    AUTO56("auto56", 5, 6, null),
    /** Adapts cleanly up to QHS 5 (1,740 kbps) without forcing QHS 5 on ISO event 0. Default. */
    AUTO5("auto5", null, 5, null, legacy = "qhs5"),
    LOCK6("lock6", 6, 6, 6),
    LOCK5("lock5", 5, 5, 5),
    LOCK4("lock4", 4, 4, 4, legacy = "qhs4"),
    LOCK3("lock3", 3, 3, 3, legacy = "qhs3");

    val locked get() = minQhs != null && minQhs == maxQhs

    /** Content of aptxble-config.cfg (strict `Key=Value`, no spaces around `=`). */
    fun configText(): String = buildString {
        appendLine("# shizuka")
        appendLine("global_settings.dynamic_ft=0")
        if (this@QleaQuality == AUTO6 || this@QleaQuality == AUTO56) {
            appendLine("global_settings.rolling_instant_threshold=100")
        }
        if (minQhs != null) appendLine("global_settings.min_qhs=$minQhs")
        appendLine("global_settings.max_qhs=$maxQhs")
        if (startQhs != null) appendLine("global_settings.force_qhs=$startQhs")
        when (this@QleaQuality) {
            AUTO5 -> {
                for (line in AUTO_CLIMB_TO_HQ5) appendLine(line)
            }
            AUTO6, AUTO56 -> {
                for (line in AUTO_CLIMB_TO_HQ5) appendLine(line)
                for (line in AUTO6_HQ6) appendLine(line)
            }
            LOCK6, LOCK5, LOCK4, LOCK3 -> Unit
        }
    }

    companion object {
        val DEFAULT = AUTO5

        // In lossless states, ADSP checks `down->instPer != 0` (0x123d4) and compares
        // quadratic `(Inst-Err * Avg-Err) / 50` against `up->avgPer` (`<=`) and `down->avgPer` (`>`).
        // `down->instPer=0` disables the lossless instPer DOWN check, `down->avgPer=10000` clears
        // worst-case FT=7 `(700*700)/50 = 9800` bursts while keeping RSSI fallback intact, and
        // `up->avgPer=200` prevents transient Inst-Err spikes from resetting the UP timer.
        private val AUTO_CLIMB_TO_HQ5 = listOf(
            "HQ3_UP.hold_ms=3000",
            "HQ3_UP.avgPer=60",
            "HQ4_LOSSLESS_UP.hold_ms=5000",
            "HQ4_LOSSLESS_UP.instPer=60",
            "HQ4_LOSSLESS_UP.avgPer=200",
            "HQ4_LOSSLESS_UP.longPer=0",
            "HQ4_LOSSLESS_UP.rssi=-78",
            "HQ4_LOSSLESS_DOWN.hold_ms=5000",
            "HQ4_LOSSLESS_DOWN.instPer=0",
            "HQ4_LOSSLESS_DOWN.avgPer=10000",
            "HQ4_LOSSLESS_DOWN.longPer=0",
            "HQ4_LOSSLESS_DOWN.rssi=-95",
            "HQ5_LOSSLESS_DOWN.hold_ms=5000",
            "HQ5_LOSSLESS_DOWN.instPer=0",
            "HQ5_LOSSLESS_DOWN.avgPer=10000",
            "HQ5_LOSSLESS_DOWN.longPer=0",
            "HQ5_LOSSLESS_DOWN.rssi=-92",
        )

        private val AUTO6_HQ6 = listOf(
            "HQ5_LOSSLESS_UP.hold_ms=5000",
            "HQ5_LOSSLESS_UP.instPer=60",
            "HQ5_LOSSLESS_UP.avgPer=200",
            "HQ6_LOSSLESS_DOWN.hold_ms=3000",
            "HQ6_LOSSLESS_DOWN.instPer=0",
            "HQ6_LOSSLESS_DOWN.avgPer=10000",
            "HQ6_LOSSLESS_DOWN.longPer=0",
            "HQ6_LOSSLESS_DOWN.rssi=-83",
        )

        /** Also takes the keys of older versions ("qhs5", "qhs6_adaptive", …). */
        fun parse(s: String?): QleaQuality? =
            s?.lowercase(Locale.ROOT)?.let { k -> entries.firstOrNull { it.key == k || it.legacy == k } }
    }
}

/**
 * aptX Adaptive LE (QLEA) transport latency profile applied live to WCN7850 controller
 * RAM Tag 248 (0x00F8) via vendor HCI command 0xFC0B (EDL_NVM_ACCESS_OPCODE), requiring
 * zero Bluetooth restart. Takes effect on the next LE_Create_CIS.
 *
 * Verified on SM-S931Z (WCN7850) + Air6 Pro (48 kHz / 24-bit, ISO_Interval = 15 ms, NSE = 4):
 *  - [NORMAL]: FT=7, NSE=4 -> 104.01 ms transport (pd 144 ms), full QHS 6 headroom.
 *  - [LOW]:    FT=2, NSE=4 -> 29.01 ms transport (pd 69 ms), zero packet loss at QHS 5 (1,730 kbps).
 *  - [ULTRA]:  FT=1, NSE=4 -> 14.01 ms transport (pd 54 ms), physical single-interval floor.
 */
enum class QleaLatency(val key: String, val ft: Int, val nse: Int, val nominalMs: Int) {
    NORMAL("normal", ft = 7, nse = 4, nominalMs = 104),
    LOW("low", ft = 2, nse = 4, nominalMs = 29),
    ULTRA("ultra", ft = 1, nse = 4, nominalMs = 14);

    companion object {
        val DEFAULT = NORMAL

        fun parse(s: String?): QleaLatency? =
            s?.lowercase(Locale.ROOT)?.let { k -> entries.firstOrNull { it.key == k } }
    }
}

data class QleaSettings(
    val priority: QleaPriority = QleaPriority.LOSSLESS_48,
    val quality: QleaQuality = QleaQuality.DEFAULT,
    val latency: QleaLatency = QleaLatency.DEFAULT,
) {
    fun renderConfig(): String = quality.configText()

    fun toJson(): JSONObject = JSONObject()
        .put("priority", priority.key)
        .put("quality", quality.key)
        .put("latency", latency.key)

    companion object {
        fun parse(j: JSONObject?): QleaSettings {
            if (j == null) return QleaSettings()
            val qualityStr = j.stringOrNull("quality") ?: j.stringOrNull("qhs")
            return QleaSettings(
                priority = QleaPriority.parse(j.stringOrNull("priority")) ?: QleaPriority.LOSSLESS_48,
                // Legacy alias for "quality".
                quality = QleaQuality.parse(qualityStr) ?: QleaQuality.DEFAULT,
                latency = QleaLatency.parse(j.stringOrNull("latency")) ?: QleaLatency.DEFAULT,
            )
        }
    }
}
