// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.core

/** Per-ear live QLEA telemetry used to detect bad CIS anchor-phase collisions. */
data class QleaEarHealth(
    val rssiDbm: Int?,
    val retransmitPct: Double?,
    val lostPerS: Double?,
)

/** Bilateral live QLEA health snapshot sampled at 1 Hz. */
data class QleaHealthSnapshot(
    val ear0: QleaEarHealth,
    val ear1: QleaEarHealth,
) {
    /**
     * True when both ears simultaneously show strong RSSI alongside severe retransmission and
     * sustained packet loss — the signature of a bad WCN7850 `LE_Create_CIS` anchor phase
     * rather than weak-signal RF fade or single-ear occlusion.
     */
    fun isBadCisAnchor(): Boolean {
        val r0 = ear0.rssiDbm ?: return false
        val r1 = ear1.rssiDbm ?: return false
        val x0 = ear0.retransmitPct ?: return false
        val x1 = ear1.retransmitPct ?: return false
        val l0 = ear0.lostPerS ?: return false
        val l1 = ear1.lostPerS ?: return false
        return r0 >= QleaAnchorGuard.MIN_STRONG_RSSI_DBM &&
            r1 >= QleaAnchorGuard.MIN_STRONG_RSSI_DBM &&
            x0 >= QleaAnchorGuard.MIN_BAD_RTX_PCT &&
            x1 >= QleaAnchorGuard.MIN_BAD_RTX_PCT &&
            l0 >= QleaAnchorGuard.MIN_BAD_LOST_PER_S &&
            l1 >= QleaAnchorGuard.MIN_BAD_LOST_PER_S
    }

    /** True when both ears are streaming cleanly with negligible packet loss. */
    fun isHealthy(): Boolean {
        val l0 = ear0.lostPerS ?: return false
        val l1 = ear1.lostPerS ?: return false
        return l0 < QleaAnchorGuard.HEALTHY_LOST_PER_S && l1 < QleaAnchorGuard.HEALTHY_LOST_PER_S
    }
}

/**
 * Detects a stuck bad CIS anchor phase (~55-67% bilateral retransmit, 10-34 pkt/s loss at
 * strong RSSI >= -65 dBm) and requests a rate-limited LE stream reopen so WCN7850 negotiates
 * a fresh CIS anchor.
 *
 * Requires [BAD_STREAK_REQUIRED] consecutive 1 Hz bad samples so 1 s PHY-transition spikes
 * never trigger, caps at [MAX_RECOVERIES_PER_STREAM] attempts per stream session with a
 * [RECOVERY_COOLDOWN_MS] cooldown, and resets once the stream stops or stays healthy.
 */
class QleaAnchorGuard {
    private var badStreak = 0
    private var healthyStreak = 0
    private var idleSinceMs = 0L
    private var recoveries = 0
    private var lastRecoveryMs = 0L

    /** Current recovery attempt count in this stream session (1..[MAX_RECOVERIES_PER_STREAM]). */
    val attemptCount: Int get() = recoveries

    /**
     * Evaluates one 1 Hz tick. Returns the 1-based attempt number (`1` or `2`) when the caller
     * should reopen the LE stream, or `null` when no action is needed.
     */
    fun evaluate(snapshot: QleaHealthSnapshot?, nowMs: Long): Int? {
        if (snapshot == null) {
            badStreak = 0
            healthyStreak = 0
            if (idleSinceMs == 0L) {
                idleSinceMs = nowMs
            } else if (nowMs - idleSinceMs >= STREAM_STOP_RESET_MS) {
                recoveries = 0
            }
            return null
        }
        idleSinceMs = 0L

        if (snapshot.isHealthy()) {
            badStreak = 0
            healthyStreak += 1
            if (healthyStreak >= HEALTHY_RESET_STREAK) {
                recoveries = 0
            }
            return null
        }
        healthyStreak = 0

        if (!snapshot.isBadCisAnchor()) {
            badStreak = 0
            return null
        }

        badStreak += 1
        if (badStreak < BAD_STREAK_REQUIRED) return null
        if (recoveries >= MAX_RECOVERIES_PER_STREAM) return null
        if (lastRecoveryMs != 0L && nowMs - lastRecoveryMs < RECOVERY_COOLDOWN_MS) return null

        badStreak = 0
        recoveries += 1
        lastRecoveryMs = nowMs
        return recoveries
    }

    fun reset() {
        badStreak = 0
        healthyStreak = 0
        idleSinceMs = 0L
        recoveries = 0
        lastRecoveryMs = 0L
    }

    companion object {
        const val MIN_STRONG_RSSI_DBM = -65
        const val MIN_BAD_RTX_PCT = 45.0
        const val MIN_BAD_LOST_PER_S = 8.0
        const val HEALTHY_LOST_PER_S = 2.0
        const val BAD_STREAK_REQUIRED = 3
        const val HEALTHY_RESET_STREAK = 5
        const val MAX_RECOVERIES_PER_STREAM = 2
        const val RECOVERY_COOLDOWN_MS = 12_000L
        const val STREAM_STOP_RESET_MS = 4_000L
    }
}
