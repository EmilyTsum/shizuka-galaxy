// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import dev.shizuka.galaxy.core.QleaPriority
import dev.shizuka.galaxy.core.QleaQuality
import dev.shizuka.galaxy.core.QleaSettings
import dev.shizuka.galaxy.core.booleanOrNull
import dev.shizuka.galaxy.core.doubleOrNull
import dev.shizuka.galaxy.core.intOrNull
import dev.shizuka.galaxy.core.longOrNull
import dev.shizuka.galaxy.core.stringOrNull
import org.json.JSONObject

/** Overall live link health derived from RSSI, packet loss, unacked retries, and 2.4 GHz Wi-Fi. */
internal enum class LinkHealth { GOOD, DEGRADED, POOR }

/** Minimal identity of an active A2DP or LE Audio device. */
internal data class DeviceSummary(
    val name: String?,
    val address: String?,
) {
    val displayName: String? get() = name ?: address

    companion object {
        fun parse(j: JSONObject?): DeviceSummary? {
            if (j == null) return null
            return DeviceSummary(
                name = j.stringOrNull("name"),
                address = j.stringOrNull("address"),
            )
        }
    }
}

/** Per-earbud IMCL telemetry snapshot (index 0 = left, 1 = right). */
internal data class EarTelemetry(
    val rssiDbm: Double?,
    val retransmitPct: Double?,
    val lostPerS: Double?,
    val lostTotal: Long,
    val unackedPerS: Double?,
    val unackedTotal: Long,
) {
    companion object {
        fun parse(j: JSONObject?): EarTelemetry = EarTelemetry(
            rssiDbm = j?.doubleOrNull("rssi_dbm")?.takeIf { it.isFinite() },
            retransmitPct = j?.doubleOrNull("retransmit_pct")?.takeIf { it.isFinite() },
            lostPerS = j?.doubleOrNull("lost_per_s")?.takeIf { it.isFinite() },
            lostTotal = j?.optLong("lost_total") ?: 0L,
            unackedPerS = j?.doubleOrNull("unacked_per_s")?.takeIf { it.isFinite() },
            unackedTotal = j?.optLong("unacked_total") ?: 0L,
        )
    }
}

/** Live aptX Adaptive LE (QLEA) telemetry snapshot from the DSP / controller. */
internal data class QleaLinkTelemetry(
    val state: String?,
    val profile: String?,
    val qhsLevel: Int?,
    val bn: Int?,
    val ft: Int?,
    val payloadBytes: Int?,
    val sampleRateHz: Int?,
    val rssiAvgDbm: Double?,
    val lostTotal: Long,
    val unackedTotal: Long,
    val lostAsymmetric: Boolean,
    val lostImbalancePerS: Double?,
    val ears: List<EarTelemetry>,
) {
    val totalLostPerS: Double get() = ears.mapNotNull { it.lostPerS }.sum()
    val totalUnackedPerS: Double get() = ears.mapNotNull { it.unackedPerS }.sum()
    val minRssiDbm: Double? get() = ears.mapNotNull { it.rssiDbm }.minOrNull() ?: rssiAvgDbm

    companion object {
        fun parse(j: JSONObject?): QleaLinkTelemetry? {
            if (j == null) return null
            val earsArr = j.optJSONArray("ears")
            val ears = if (earsArr != null) {
                (0 until earsArr.length()).map { i -> EarTelemetry.parse(earsArr.optJSONObject(i)) }
            } else {
                emptyList()
            }
            return QleaLinkTelemetry(
                state = j.stringOrNull("state"),
                profile = j.stringOrNull("profile"),
                qhsLevel = j.intOrNull("qhs_level"),
                bn = j.intOrNull("bn"),
                ft = j.intOrNull("ft"),
                payloadBytes = j.intOrNull("payload_bytes"),
                sampleRateHz = j.intOrNull("sample_rate_hz"),
                rssiAvgDbm = j.doubleOrNull("rssi_avg_dbm")?.takeIf { it.isFinite() },
                lostTotal = j.optLong("lost_total"),
                unackedTotal = j.optLong("unacked_total"),
                lostAsymmetric = j.optBoolean("lost_asymmetric"),
                lostImbalancePerS = j.doubleOrNull("lost_imbalance_per_s")?.takeIf { it.isFinite() },
                ears = ears,
            )
        }
    }
}

/** Typed view of `helper_status.link`. */
internal data class LinkState(
    val active: Boolean,
    val level: Int?,
    val lossless: Boolean,
    val bitrateBps: Long?,
    val targetBps: Long?,
    val rssiDbm: Int?,
    val wifi24Ghz: Boolean,
    val qlea: QleaLinkTelemetry?,
) {
    val bitrateKbps: Long? get() = bitrateBps?.let { it / 1000L }
    val targetKbps: Long? get() = targetBps?.let { it / 1000L }

    companion object {
        fun parse(j: JSONObject?): LinkState? {
            if (j == null) return null
            return LinkState(
                active = j.optBoolean("active"),
                level = j.intOrNull("level"),
                lossless = j.optBoolean("lossless"),
                bitrateBps = j.longOrNull("bitrate_bps"),
                targetBps = j.longOrNull("target_bps"),
                rssiDbm = j.intOrNull("rssi_dbm"),
                wifi24Ghz = j.booleanOrNull("wifi_24ghz") == true,
                qlea = QleaLinkTelemetry.parse(j.optJSONObject("qlea")),
            )
        }
    }
}

/** Typed view of `helper_status.qlea`. */
internal data class QleaState(
    val priority: QleaPriority,
    val quality: QleaQuality,
    val latency: dev.shizuka.galaxy.core.QleaLatency = dev.shizuka.galaxy.core.QleaLatency.DEFAULT,
    val leDevice: DeviceSummary?,
) {
    companion object {
        fun parse(j: JSONObject?, a2dpActive: Boolean): QleaState {
            val settings = QleaSettings.parse(j)
            return QleaState(
                priority = settings.priority,
                quality = settings.quality,
                latency = settings.latency,
                leDevice = if (a2dpActive) null else DeviceSummary.parse(j?.optJSONObject("le_device")),
            )
        }
    }
}

internal enum class SwitchPhase { PENDING, FAILED, OTHER }

/** Typed view of `helper_status.transport_switch`. */
internal data class TransportSwitchState(
    val phase: SwitchPhase,
    val target: String?,
    val address: String?,
    val name: String?,
    val error: String?,
) {
    val isPending: Boolean get() = phase == SwitchPhase.PENDING
    val isFailed: Boolean get() = phase == SwitchPhase.FAILED
    val isActive: Boolean get() = isPending || isFailed

    companion object {
        fun parse(j: JSONObject?): TransportSwitchState? {
            if (j == null) return null
            val phase = when (j.stringOrNull("state")) {
                "pending" -> SwitchPhase.PENDING
                "failed" -> SwitchPhase.FAILED
                else -> SwitchPhase.OTHER
            }
            return TransportSwitchState(
                phase = phase,
                target = j.stringOrNull("target"),
                address = j.stringOrNull("address"),
                name = j.stringOrNull("name"),
                error = j.stringOrNull("error"),
            )
        }
    }
}

/** Pure-JVM link telemetry calculations shared across UI components and unit tests. */
internal object LinkTelemetry {
    fun computeLinkHealth(link: LinkState): LinkHealth {
        val q = link.qlea
        if (q != null) {
            if (q.lostAsymmetric || q.totalLostPerS >= 0.5) return LinkHealth.POOR
            val minRssi = q.minRssiDbm
            if (q.totalUnackedPerS >= 0.5 || (minRssi != null && minRssi <= -78.0) || link.wifi24Ghz) {
                return LinkHealth.DEGRADED
            }
            return LinkHealth.GOOD
        }
        val rssi = link.rssiDbm
        if (rssi != null && rssi <= -82) return LinkHealth.POOR
        if (link.wifi24Ghz || (rssi != null && rssi <= -75)) return LinkHealth.DEGRADED
        return LinkHealth.GOOD
    }

    /** Compact QHS level / range / lock badge string (locale-neutral for pills and tests). */
    fun formatQhsLabel(activeQhs: Int?, quality: QleaQuality): String {
        val min = quality.minQhs
        val max = quality.maxQhs
        return when {
            activeQhs != null && quality.locked -> "QHS $activeQhs (locked)"
            activeQhs != null && min != null -> "QHS $activeQhs ($min–$max)"
            activeQhs != null -> "QHS $activeQhs / max $max"
            quality.locked -> "– (locked $max)"
            min != null -> "– ($min–$max)"
            else -> "– / max $max"
        }
    }

    /** Nominal LE Audio transport latency in ms for low-latency or configured QLEA latency modes. */
    fun estimatedLatencyMs(
        priority: QleaPriority,
        ft: Int? = null,
        latency: dev.shizuka.galaxy.core.QleaLatency? = null,
    ): Int? = when {
        priority == QleaPriority.LC3_LL -> 14
        ft != null && ft > 0 -> when (ft) {
            1 -> 14
            2 -> 29
            5 -> 74
            7 -> 104
            8 -> 119
            else -> latency?.nominalMs
        }
        latency != null -> latency.nominalMs
        else -> null
    }
}
