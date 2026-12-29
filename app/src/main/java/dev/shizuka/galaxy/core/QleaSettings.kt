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
 * aptX Adaptive LE quality: the locked QHS level written to
 * /data/vendor/audio_dsp/aptxble-config.cfg and read at each CreateEncoder.
 *
 * Adaptive QHS modes are intentionally omitted: Qualcomm's signed ADSP encoder
 * (`spf-aptx-adaptive3-ble-enc.so.1`) hardcodes ~15 s zero-loss climb rules,
 * bounces back to HQ4_LOSSLESS on a single retry, and triggers WCN7850 bad CIS
 * anchors on mid-stream PHY switches. Locked QHS levels start directly at the
 * requested PHY/PDU from ISO event 0 and stay stable.
 *
 * `spf-aptx-adaptive3-ble-enc.so.1`'s `read_simple_config` uses `strtok` without
 * stripping spaces, so every entry must use strict `Key=Value` with zero spaces
 * around `=`.
 */
enum class QleaQuality(val key: String, val minQhs: Int, val maxQhs: Int, val startQhs: Int) {
    LOCK6("lock6", 6, 6, 6),
    LOCK5("lock5", 5, 5, 5),
    LOCK4("lock4", 4, 4, 4),
    LOCK3("lock3", 3, 3, 3);

    val locked get() = true

    /** True when this profile permits QHS 6 (~1.9 Mbps), which requires FT >= 5 (NORMAL, BALANCED, or HIGH). */
    val usesQhs6: Boolean get() = maxQhs >= 6

    /** Caps QHS 6 to QHS 5 when [latency] is LOW or ULTRA (FT <= 2). */
    fun cappedFor(latency: QleaLatency): QleaQuality =
        if (!latency.allowsQhs6 && usesQhs6) LOCK5 else this

    /** Content of aptxble-config.cfg (strict `Key=Value`, no spaces around `=`). */
    fun configText(latency: QleaLatency = QleaLatency.NORMAL): String {
        val eff = cappedFor(latency)
        return buildString {
            appendLine("# shizuka")
            appendLine("global_settings.dynamic_ft=0")
            appendLine("global_settings.min_qhs=${eff.minQhs}")
            appendLine("global_settings.max_qhs=${eff.maxQhs}")
            appendLine("global_settings.force_qhs=${eff.startQhs}")
        }
    }

    companion object {
        val DEFAULT = LOCK5

        /** Parses current keys and migrates legacy adaptive/QHS keys from older versions. */
        fun parse(s: String?): QleaQuality? = when (s?.lowercase(Locale.ROOT)) {
            "lock6" -> LOCK6
            "lock5", "auto56", "auto6", "auto5", "qhs6_adaptive", "qhs5" -> LOCK5
            "lock4", "qhs4" -> LOCK4
            "lock3", "qhs3" -> LOCK3
            else -> null
        }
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
