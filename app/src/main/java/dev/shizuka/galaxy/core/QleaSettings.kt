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
    /** Game mode: LC3 7.5 ms / 330.7 kbps low-latency first (bypasses QLEA JNI hooks). */
    LC3_LL("lc3_ll"),
    /** Stock LC3 first (bypasses QLEA hooks for A/B comparison). */
    LC3("lc3");

    /** True when aptX Adaptive LE (QLEA) JNI hooks should be active. */
    val isAptx: Boolean get() = this == LOSSLESS_48 || this == HQ_96

    companion object {
        fun parse(s: String?): QleaPriority? =
            s?.lowercase(Locale.ROOT)?.let { k -> entries.firstOrNull { it.key == k } }
    }
}

/**
 * aptX Adaptive LE quality: the QHS levels the DSP encoder may use, written to
 * /data/vendor/audio_dsp/aptxble-config.cfg and read at each CreateEncoder.
 * The encoder state follows the QHS level (HQ3 … HQ6_LOSSLESS; Lossless at 48 kHz
 * from QHS 4). [minQhs] = [maxQhs] locks it, the LE counterpart of the quality lock.
 *
 * Checked on the SM-S931Z with the Air6 Pro: [AUTO5] sets `max_qhs = 5` with no
 * `min_qhs` or `force_qhs`, so the encoder starts at QHS 3 and adapts cleanly up
 * to QHS 5 (1,740 kbps) without forcing QHS 5 on ISO event 0. QHS 6 (982 B PDUs)
 * loses packets with the Air6 Pro, so no lock at 6 is offered.
 */
enum class QleaQuality(val key: String, val minQhs: Int?, val maxQhs: Int, val startQhs: Int?, private val legacy: String? = null) {
    /** Adapts up to QHS 6 (2.1 Mbps), stepping down when the link reports losses. */
    AUTO6("auto6", null, 6, null, legacy = "qhs6_adaptive"),
    /** Adapts cleanly up to QHS 5 (1,740 kbps) without forcing QHS 5 on ISO event 0. Default. */
    AUTO5("auto5", null, 5, null, legacy = "qhs5"),
    LOCK5("lock5", 5, 5, 5),
    LOCK4("lock4", 4, 4, 4, legacy = "qhs4"),
    LOCK3("lock3", 3, 3, 3, legacy = "qhs3");

    val locked get() = minQhs != null

    /** Content of aptxble-config.cfg. */
    fun configText(): String = buildString {
        appendLine("# shizuka")
        if (minQhs != null) appendLine("global_settings.min_qhs = $minQhs")
        appendLine("global_settings.max_qhs = $maxQhs")
        if (startQhs != null) appendLine("global_settings.force_qhs = $startQhs")
    }

    companion object {
        val DEFAULT = AUTO5

        /** Also takes the keys of older versions ("qhs5", "qhs6_adaptive", …). */
        fun parse(s: String?): QleaQuality? =
            s?.lowercase(Locale.ROOT)?.let { k -> entries.firstOrNull { it.key == k || it.legacy == k } }
    }
}

data class QleaSettings(
    val priority: QleaPriority = QleaPriority.LOSSLESS_48,
    val quality: QleaQuality = QleaQuality.DEFAULT,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("priority", priority.key)
        .put("quality", quality.key)

    companion object {
        fun parse(j: JSONObject?): QleaSettings {
            if (j == null) return QleaSettings()
            return QleaSettings(
                priority = QleaPriority.parse(j.optStringOrNull("priority")) ?: QleaPriority.LOSSLESS_48,
                // Legacy alias for "quality".
                quality = QleaQuality.parse(j.optStringOrNull("quality") ?: j.optStringOrNull("qhs")) ?: QleaQuality.DEFAULT,
            )
        }
    }
}
