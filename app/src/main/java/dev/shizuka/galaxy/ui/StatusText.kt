// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import android.content.Context
import dev.shizuka.galaxy.R
import dev.shizuka.galaxy.core.QleaPriority
import dev.shizuka.galaxy.core.stringOrNull
import org.json.JSONObject

/** The status in words, shared by the screens and tile that show the same thing. */
internal class StatusText(private val c: Context) {
    /**
     * What plays now: the A2DP codec and format, or over LE Audio the aptX
     * format in use. Over LE nothing is negotiated until playback starts, so
     * while idle this is what was chosen (aptX 48 / 96 kHz / Low Latency, or LC3).
     */
    fun playing(n: Now): String {
        n.dev?.let { return codec(it) }
        if (n.leDev == null) return c.getString(R.string.now_no_device)
        val link = n.linkState?.takeIf { it.active } ?: return when {
            !n.qleaOn -> c.getString(R.string.now_le_lc3)
            n.lePriorityEnum == QleaPriority.LC3_LL -> c.getString(R.string.now_le_lc3_ll)
            n.lePriorityEnum == QleaPriority.LC3 -> c.getString(R.string.now_le_lc3)
            n.lePriorityEnum == QleaPriority.APTX_LL -> c.getString(R.string.now_qlea_ll)
            n.lePriorityEnum == QleaPriority.HQ_96 -> c.getString(R.string.now_qlea, CodecLabels.khz(96000))
            else -> c.getString(R.string.now_qlea_lossless, CodecLabels.khz(48000))
        }
        val q = link.qlea
        val rate = q?.sampleRateHz ?: return c.getString(when {
            n.leGameMode -> R.string.now_le_lc3_ll
            !n.leUsesAptx -> R.string.now_le_lc3
            else -> R.string.now_le_audio
        })
        if (n.leAptxLowLatency) {
            return c.getString(R.string.now_qlea_ll_rate, CodecLabels.khz(rate))
        }
        return c.getString(if (link.lossless) R.string.now_qlea_lossless else R.string.now_qlea, CodecLabels.khz(rate))
    }

    fun codec(dev: JSONObject): String {
        val name = CodecLabels.name(c, dev.optInt("codec_type", -1), dev.optLong("codec_specific1"))
        return "$name · ${CodecLabels.khz(dev.optInt("sample_rate_hz"))} kHz / ${dev.optInt("bits_per_sample")} bit"
    }

    /** The earbuds and how they are connected. */
    fun connection(n: Now): String = when {
        !n.connected -> c.getString(R.string.device_none)
        else -> c.getString(if (n.leDev != null) R.string.device_connected_le else R.string.device_connected_a2dp) +
            if (n.streaming) c.getString(R.string.device_playing) else ""
    }

    /** The encoder's level and bitrate now, locked or not. */
    fun encoder(n: Now): String {
        n.linkError?.let { return c.getString(R.string.link_error_status, FeatureLabels.humanize(c, it)) }
        val link = n.linkState ?: return c.getString(R.string.quality_reading)
        if (!link.active) return c.getString(R.string.quality_idle)
        val level = link.level
        val levelText = when {
            level != null && link.lossless -> c.getString(R.string.quality_level_lossless, level)
            level != null -> c.getString(R.string.quality_level, level)
            n.lockHeld > 0 -> c.getString(R.string.quality_level_locked, n.lockHeld)
            else -> c.getString(R.string.quality_level_unknown)
        }
        val kbps = link.bitrateKbps?.let { c.getString(R.string.kbps, it) }
        // Over LE the QHS is usually the level; show it only when they differ.
        val qhs = link.qlea?.qhsLevel?.takeIf { it != level }?.let { c.getString(R.string.link_qhs, it) }
        return listOfNotNull(levelText, kbps, qhs).joinToString(" · ")
    }

    /** Whether the Classic lock really holds now, not just what is set (design #10). */
    fun classicLock(n: Now): String {
        val h = n.h ?: return c.getString(R.string.lock_unknown)
        if (n.phase("quality_lock") == "off") return c.getString(R.string.lock_feature_off)
        val q = h.optJSONObject("quality_lock") ?: return c.getString(R.string.lock_unknown)
        val mode = q.stringOrNull("mode") ?: return c.getString(R.string.lock_not_lockable)
        val level = q.optInt("level")
        if (level == 0) return c.getString(R.string.lock_off_for_mode, c.getString(lockModeTitle(mode)))
        if (h.optJSONObject("hal_hook") == null) return c.getString(R.string.lock_no_hook, level)
        return when (q.stringOrNull("graph")) {
            "ok" -> c.getString(R.string.lock_applied, level)
            "none" -> c.getString(R.string.lock_waiting, level)
            "init_failed" -> c.getString(R.string.lock_failed, level, h.optJSONObject("hal_hook")?.stringOrNull("last_result") ?: "?")
            else -> c.getString(R.string.lock_reopening, level)
        }
    }

    /** How often the hook applied the lock, missed the rate, and reopened the stream; null without a hook. */
    fun lockCounts(n: Now): String? {
        val h = n.h ?: return null
        val hook = h.optJSONObject("hal_hook") ?: return null
        val q = h.optJSONObject("quality_lock") ?: return null
        return c.getString(R.string.lock_counts, hook.optLong("applied"), hook.optLong("rate_mismatch"), q.optInt("restarts"))
    }

    /** RSSI and bitrate in one line, for the main screen's signal row. */
    fun linkShort(n: Now): String {
        n.linkError?.let { return c.getString(R.string.link_error_status, FeatureLabels.humanize(c, it)) }
        val link = n.linkState?.takeIf { n.streaming } ?: return c.getString(R.string.signal_idle)
        val q = link.qlea
        val rssi = if (q != null) ears(q.ears, { it.rssiDbm }) { it.toInt().toString() }?.let { c.getString(R.string.link_rssi_ears, it) }
            else link.rssiDbm?.let { c.getString(R.string.link_rssi, it) }
        val kbps = link.bitrateKbps?.let { c.getString(R.string.kbps, it) }
        val asym = if (q?.lostAsymmetric == true) c.getString(R.string.link_lost_asym_short) else null
        return listOfNotNull(rssi, kbps, asym).joinToString(" · ").ifEmpty { c.getString(R.string.quality_reading) }
    }

    /** "L −44 / R −39" from typed per-earbud telemetry, or null when neither reported the metric. */
    fun ears(ears: List<EarTelemetry>, pick: (EarTelemetry) -> Double?, fmt: (Double) -> String): String? {
        val l = ears.getOrNull(0)?.let(pick)
        val r = ears.getOrNull(1)?.let(pick)
        if (l == null && r == null) return null
        return c.getString(R.string.link_ears, l?.let(fmt) ?: "–", r?.let(fmt) ?: "–")
    }

    /** Short display label for a [QleaPriority] mode. */
    fun leModeLabel(priority: QleaPriority): String = c.getString(when (priority) {
        QleaPriority.LOSSLESS_48 -> R.string.codec_le_mode_48k
        QleaPriority.HQ_96 -> R.string.codec_le_mode_96k
        QleaPriority.APTX_LL -> R.string.codec_le_mode_aptx_ll
        QleaPriority.LC3_LL -> R.string.codec_le_lc3_ll
        QleaPriority.LC3 -> R.string.codec_le_lc3
    })

    /** Localized label for [LinkHealth]. */
    fun healthLabel(health: LinkHealth): String = c.getString(when (health) {
        LinkHealth.GOOD -> R.string.link_health_good
        LinkHealth.DEGRADED -> R.string.link_health_degraded
        LinkHealth.POOR -> R.string.link_health_poor
    })

    companion object {
        /** The Classic lock modes, in screen order. */
        val LOCK_MODES = listOf("hq96", "hq48", "lossless")

        fun lockModeTitle(mode: String) = when (mode) {
            "hq96" -> R.string.level_hq96
            "hq48" -> R.string.level_hq48
            else -> R.string.level_lossless
        }
    }
}
