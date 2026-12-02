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
    /** Stock LC3 first (bypasses QLEA hooks for A/B comparison). */
    LC3("lc3");

    companion object {
        fun parse(s: String?): QleaPriority? =
            s?.lowercase(Locale.ROOT)?.let { k -> entries.firstOrNull { it.key == k } }
    }
}

/** QHS rate ceiling and force behavior written to /data/vendor/audio_dsp/aptxble-config.cfg. */
enum class QleaQhsMode(val key: String, val maxQhs: Int, val forceQhs: Int?) {
    /** Stable 1,740 kbps (816 B/PDU, unack=0). Default. */
    QHS5_STABLE("qhs5", 5, 5),
    /** Adaptive up to QHS 6 (2.1 Mbps), stepping down via genuine IMCL when RF drops. */
    QHS6_ADAPTIVE("qhs6_adaptive", 6, null),
    /** Capped at QHS 4 (1,390 kbps). */
    QHS4_CAP("qhs4", 4, 4),
    /** Capped at QHS 3 (1,032 kbps). */
    QHS3_CAP("qhs3", 3, 3);

    /** Content of /data/vendor/audio_dsp/aptxble-config.cfg read by the ADSP encoder at CreateEncoder. */
    fun configText(): String = buildString {
        appendLine("# shizuka")
        appendLine("global_settings.max_qhs = $maxQhs")
        if (forceQhs != null) appendLine("global_settings.force_qhs = $forceQhs")
    }

    companion object {
        fun parse(s: String?): QleaQhsMode? =
            s?.lowercase(Locale.ROOT)?.let { k -> entries.firstOrNull { it.key == k } }
    }
}

data class QleaSettings(
    val priority: QleaPriority = QleaPriority.LOSSLESS_48,
    val qhs: QleaQhsMode = QleaQhsMode.QHS5_STABLE,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("priority", priority.key)
        .put("qhs", qhs.key)

    companion object {
        fun parse(j: JSONObject?): QleaSettings {
            if (j == null) return QleaSettings()
            return QleaSettings(
                priority = QleaPriority.parse(j.optString("priority")) ?: QleaPriority.LOSSLESS_48,
                qhs = QleaQhsMode.parse(j.optString("qhs")) ?: QleaQhsMode.QHS5_STABLE,
            )
        }
    }
}
