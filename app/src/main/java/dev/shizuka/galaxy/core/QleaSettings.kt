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
 * Checked on the SM-S931Z with the Air6 Pro: [AUTO5] sets `min_qhs=4, max_qhs=5` with no
 * `force_qhs`, so the encoder starts directly in HQ4_LOSSLESS (`BN=2`, Lossless) — avoiding
 * the audible `HQ3 (BN=1, Lossy) -> HQ4_LOSSLESS (BN=2, Lossless)` screech — and adapts
 * cleanly up to QHS 5 (1,740 kbps) without forcing QHS 5 on ISO event 0. [LOCK6] locks at
 * QHS 6 (with tuned controller NVM Max_PDU=856 for zero-loss 1,826 kbps).
 *
 * `spf-aptx-adaptive3-ble-enc.so.1`'s `read_simple_config` uses `strtok` without
 * stripping spaces, so every entry must use strict `Key=Value` with zero spaces
 * around `=`. `global_settings.dynamic_ft=0` is emitted because `dynamic_ft=1`
 * is a no-op for lossless states and leaves `ft_hold_ms=0`, blocking HQ4 -> HQ5.
 */
enum class QleaQuality(val key: String, val minQhs: Int?, val maxQhs: Int, val startQhs: Int?, private val legacy: String? = null) {
    /** Starts in HQ4_LOSSLESS (min_qhs=4) and adapts up to QHS 6 (~1.9 Mbps), avoiding BN=1->BN=2 glitches. */
    AUTO6("auto6", 4, 6, null, legacy = "qhs6_adaptive"),
    /** Starts in HQ5_LOSSLESS (min_qhs=5) and adapts smoothly HQ5_LOSSLESS <-> HQ6_LOSSLESS without QHS4->QHS5 glitches. */
    AUTO56("auto56", 5, 6, null),
    /** Starts in HQ4_LOSSLESS (min_qhs=4) and adapts cleanly up to QHS 5 (1,740 kbps) without HQ3->HQ4 glitches. Default. */
    AUTO5("auto5", 4, 5, null, legacy = "qhs5"),
    LOCK6("lock6", 6, 6, 6),
    LOCK5("lock5", 5, 5, 5),
    LOCK4("lock4", 4, 4, 4, legacy = "qhs4"),
    LOCK3("lock3", 3, 3, 3, legacy = "qhs3");

    val locked get() = minQhs != null && minQhs == maxQhs

    /** True when this profile permits QHS 6 (~1.9 Mbps), which requires FT >= 5 (NORMAL or BALANCED). */
    val usesQhs6: Boolean get() = maxQhs >= 6

    /** Caps QHS 6 profiles to QHS 5 when [latency] is LOW or ULTRA (FT <= 2), preserving min_qhs=5 for AUTO56. */
    fun cappedFor(latency: QleaLatency): QleaQuality = when {
        latency.allowsQhs6 || !usesQhs6 -> this
        locked || this == AUTO56 -> LOCK5
        else -> AUTO5
    }

    /** Content of aptxble-config.cfg (strict `Key=Value`, no spaces around `=`). */
    fun configText(latency: QleaLatency = QleaLatency.NORMAL): String {
        val eff = cappedFor(latency)
        return buildString {
            appendLine("# shizuka")
            appendLine("global_settings.dynamic_ft=0")
            if (!eff.locked) {
                appendLine("global_settings.rolling_instant_threshold=200")
            }
            if (eff.minQhs != null) appendLine("global_settings.min_qhs=${eff.minQhs}")
            appendLine("global_settings.max_qhs=${eff.maxQhs}")
            if (eff.startQhs != null) appendLine("global_settings.force_qhs=${eff.startQhs}")
            when (eff) {
                AUTO5 -> {
                    val lines = if (latency.allowsQhs6) AUTO_CLIMB_TO_HQ5 else AUTO_CLIMB_TO_HQ5_LOW_LATENCY
                    for (line in lines) appendLine(line)
                }
                AUTO56 -> {
                    for (line in AUTO6_HQ6) appendLine(line)
                }
                AUTO6 -> {
                    for (line in AUTO_CLIMB_TO_HQ5) appendLine(line)
                    for (line in AUTO6_HQ6) appendLine(line)
                }
                LOCK6, LOCK5, LOCK4, LOCK3 -> Unit
            }
        }
    }

    companion object {
        val DEFAULT = AUTO5

        // In `spf-aptx-adaptive3-ble-enc.so.1` (`run_state_machine`):
        // - `last_move_was_up == 1` bypasses `DOWN.hold_ms` (0x13604), so any PER spike during the
        //   ~1 s WCN7850 QHS PHY switchover immediately collapses the link back down if PER triggers.
        // - `(Inst-Err * Avg-Err) / 50` (0x123d8..0x1241c) reaches up to 20,000 when Inst/Avg=1000
        //   (100.0%), so `avgPer=20001` cleanly suppresses switchover false-downs on FT >= 5.
        // - Never emit `DOWN.instPer=0`: in state 5 (`HQ6_LOSSLESS`, 0x12c20..0x12c94), the rolling
        //   leaky bucket tests `instErr >= (float)DOWN.instPer`, so `0` matches even 0.0% error on
        //   every packet. Using `instPer=1000` + `rolling_instant_threshold=200` keeps the leaky
        //   bucket at 0 while RSSI step-down (`-88` / `-83` dBm, >= 11 dB hysteresis) stays active.
        private val AUTO_CLIMB_TO_HQ5 = listOf(
            "HQ4_LOSSLESS_UP.hold_ms=3000",
            "HQ4_LOSSLESS_UP.instPer=90",
            "HQ4_LOSSLESS_UP.avgPer=320",
            "HQ4_LOSSLESS_UP.longPer=0",
            "HQ4_LOSSLESS_UP.rssi=-76",
            "HQ5_LOSSLESS_DOWN.hold_ms=5000",
            "HQ5_LOSSLESS_DOWN.instPer=1000",
            "HQ5_LOSSLESS_DOWN.avgPer=20001",
            "HQ5_LOSSLESS_DOWN.longPer=0",
            "HQ5_LOSSLESS_DOWN.rssi=-88",
        )

        // At LOW (FT=2) / ULTRA (FT=1), packet flush bursts are much shorter than FT=5 and
        // asymmetric L/R loss causes audible glitches unless PER-based step-down is active.
        // Wide UP/DOWN deadbands (instPer 80 vs 130, avgPer 250 vs 1250, RSSI -74 vs -85)
        // clear healthy 1-7% retransmit and brief PHY switchover spikes without oscillating.
        private val AUTO_CLIMB_TO_HQ5_LOW_LATENCY = listOf(
            "HQ4_LOSSLESS_UP.hold_ms=4000",
            "HQ4_LOSSLESS_UP.instPer=80",
            "HQ4_LOSSLESS_UP.avgPer=250",
            "HQ4_LOSSLESS_UP.longPer=0",
            "HQ4_LOSSLESS_UP.rssi=-74",
            "HQ5_LOSSLESS_DOWN.hold_ms=5000",
            "HQ5_LOSSLESS_DOWN.instPer=130",
            "HQ5_LOSSLESS_DOWN.avgPer=1250",
            "HQ5_LOSSLESS_DOWN.longPer=0",
            "HQ5_LOSSLESS_DOWN.rssi=-85",
        )

        // Live-verified on SM-S931Z + Air6 Pro: healthy QHS 5 links run 1-7% retransmit, so
        // instPer=100 (10.0%) / avgPer=320 / hold_ms=5000 climbs reliably to HQ6_LOSSLESS with
        // zero loss, and nonzero instPer=1000 / avgPer=20001 prevents both the 1 s PHY-switchover
        // collapse (`HQ6_LOSSLESS_DOWN` jumps straight to `HQ4_LOSSLESS`) and the state-5 rolling
        // leaky-bucket saturation bug.
        private val AUTO6_HQ6 = listOf(
            "HQ5_LOSSLESS_UP.hold_ms=5000",
            "HQ5_LOSSLESS_UP.instPer=100",
            "HQ5_LOSSLESS_UP.avgPer=320",
            "HQ5_LOSSLESS_UP.longPer=0",
            "HQ5_LOSSLESS_UP.rssi=-72",
            "HQ6_LOSSLESS_DOWN.hold_ms=4000",
            "HQ6_LOSSLESS_DOWN.instPer=1000",
            "HQ6_LOSSLESS_DOWN.avgPer=20001",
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
 *  - [HIGH]:     FT=8, NSE=4 -> 119.01 ms transport (pd 159 ms), fits Air6 Pro 120 ms ASCS ceiling with WCN7850 A1 work-stealing.
 *  - [NORMAL]:   FT=7, NSE=4 -> 104.01 ms transport (pd 144 ms), full QHS 6 headroom.
 *  - [BALANCED]: FT=5, NSE=4 -> 74.01 ms transport (pd 114 ms), stock Hamilton NVM default.
 *  - [LOW]:      FT=2, NSE=4 -> 29.01 ms transport (pd 69 ms), zero packet loss at QHS 5 (1,730 kbps).
 *  - [ULTRA]:    FT=1, NSE=4 -> 14.01 ms transport (pd 54 ms), physical single-interval floor.
 */
enum class QleaLatency(val key: String, val ft: Int, val nse: Int, val nominalMs: Int) {
    HIGH("high", ft = 8, nse = 4, nominalMs = 119),
    NORMAL("normal", ft = 7, nse = 4, nominalMs = 104),
    BALANCED("balanced", ft = 5, nse = 4, nominalMs = 74),
    LOW("low", ft = 2, nse = 4, nominalMs = 29),
    ULTRA("ultra", ft = 1, nse = 4, nominalMs = 14);

    /** True when FT is high enough (>= 5) to permit QHS 6 and normal adaptive step-down thresholds. */
    val allowsQhs6: Boolean get() = ft >= 5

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
    fun effectiveQuality(): QleaQuality = quality.cappedFor(latency)

    fun renderConfig(): String = quality.configText(latency)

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
