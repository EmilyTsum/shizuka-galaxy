// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.core

/** Reason [QleaAnchorGuard] requested an LE stream reopen. */
enum class QleaRecoveryReason(val label: String) {
    /** Bilateral bad WCN7850 CIS anchor (~45%+ rtx, >=8 pkt/s loss on both ears at strong RSSI). */
    BILATERAL_ANCHOR("bad CIS anchor"),
    /** Unilateral / asymmetric L/R CIS flush desync at strong RSSI (e.g. post-dropout phase slip). */
    ASYMMETRIC_FLUSH("asymmetric L/R flush desync"),
    /** Sustained unilateral retransmit / unacked skew at strong RSSI (e.g. FT=7 L/R delivery lag without flush). */
    ASYMMETRIC_RETRANSMIT("asymmetric L/R retransmit skew"),
}

/** Per-ear live QLEA telemetry used to detect bad CIS anchor-phase collisions. */
data class QleaEarHealth(
    val rssiDbm: Int?,
    val retransmitPct: Double?,
    val lostPerS: Double?,
    val unackedPerS: Double? = null,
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

    /**
     * True when both ears show strong RSSI while one CIS flushes heavily and the other is clean
     * (or at least 3x lower) — a signature of unilateral/asymmetric L/R CIS desync after a dropout.
     */
    fun isAsymmetricFlush(): Boolean {
        val r0 = ear0.rssiDbm ?: return false
        val r1 = ear1.rssiDbm ?: return false
        val l0 = ear0.lostPerS ?: return false
        val l1 = ear1.lostPerS ?: return false
        if (r0 < QleaAnchorGuard.MIN_STRONG_RSSI_DBM || r1 < QleaAnchorGuard.MIN_STRONG_RSSI_DBM) return false
        val hi = maxOf(l0, l1)
        val lo = minOf(l0, l1)
        return hi >= QleaAnchorGuard.MIN_ASYMMETRIC_LOST_PER_S &&
            (lo < 1.0 || hi / lo >= QleaAnchorGuard.ASYMMETRIC_FLUSH_RATIO)
    }

    /**
     * True when both ears show strong RSSI while one CIS has heavy retransmission or unacked
     * packet skew relative to the other (causing 30-90 ms differential L/R delivery at FT=7
     * even before packets reach flush timeout).
     */
    fun isAsymmetricRetransmit(): Boolean {
        val r0 = ear0.rssiDbm ?: return false
        val r1 = ear1.rssiDbm ?: return false
        if (r0 < QleaAnchorGuard.MIN_STRONG_RSSI_DBM || r1 < QleaAnchorGuard.MIN_STRONG_RSSI_DBM) return false
        val x0 = ear0.retransmitPct
        val x1 = ear1.retransmitPct
        val rtxSkew = if (x0 != null && x1 != null) {
            val hi = maxOf(x0, x1)
            val lo = minOf(x0, x1)
            hi >= QleaAnchorGuard.MIN_ASYMMETRIC_RTX_PCT &&
                (lo < QleaAnchorGuard.ASYMMETRIC_RTX_FLOOR_PCT || hi / lo >= QleaAnchorGuard.ASYMMETRIC_FLUSH_RATIO)
        } else false
        val u0 = ear0.unackedPerS
        val u1 = ear1.unackedPerS
        val unackedSkew = if (u0 != null && u1 != null) {
            val hi = maxOf(u0, u1)
            val lo = minOf(u0, u1)
            hi >= QleaAnchorGuard.MIN_ASYMMETRIC_UNACKED_PER_S &&
                (lo < 1.0 || hi / lo >= QleaAnchorGuard.ASYMMETRIC_FLUSH_RATIO)
        } else false
        return rtxSkew || unackedSkew
    }

    /** True when both ears are streaming cleanly with negligible packet loss and no asymmetric retry skew. */
    fun isHealthy(): Boolean {
        val l0 = ear0.lostPerS ?: return false
        val l1 = ear1.lostPerS ?: return false
        return l0 < QleaAnchorGuard.HEALTHY_LOST_PER_S &&
            l1 < QleaAnchorGuard.HEALTHY_LOST_PER_S &&
            !isAsymmetricRetransmit()
    }
}

/**
 * Detects a stuck bad CIS anchor phase (~55-67% bilateral retransmit, 10-34 pkt/s loss at
 * strong RSSI >= -65 dBm) or sustained unilateral/asymmetric L/R CIS flush or retransmit skew
 * at strong RSSI, and requests a rate-limited LE stream reopen so WCN7850 negotiates a fresh CIS anchor.
 *
 * Requires [BAD_STREAK_REQUIRED] consecutive 1 Hz bilateral bad samples (or
 * [ASYMMETRIC_STREAK_REQUIRED] consecutive 1 Hz asymmetric-flush samples, or
 * [ASYMMETRIC_RTX_STREAK_REQUIRED] consecutive 1 Hz asymmetric-retransmit samples) so brief 1-2 s
 * PHY-transition spikes never trigger, caps at [MAX_RECOVERIES_PER_STREAM] attempts per stream
 * session with a [RECOVERY_COOLDOWN_MS] cooldown, and resets once the stream stops or stays healthy.
 */
class QleaAnchorGuard {
    private var badStreak = 0
    private var asymStreak = 0
    private var asymRtxStreak = 0
    private var healthyStreak = 0
    private var idleSinceMs = 0L
    private var recoveries = 0
    private var lastRecoveryMs = 0L

    /** Current recovery attempt count in this stream session (1..[MAX_RECOVERIES_PER_STREAM]). */
    val attemptCount: Int get() = recoveries

    /** Reason for the most recent recovery trigger, or `null` if none yet / after [reset]. */
    var lastReason: QleaRecoveryReason? = null
        private set

    /**
     * Evaluates one 1 Hz tick. Returns the 1-based attempt number (`1` or `2`) when the caller
     * should reopen the LE stream, or `null` when no action is needed.
     */
    fun evaluate(snapshot: QleaHealthSnapshot?, nowMs: Long): Int? {
        if (snapshot == null) {
            badStreak = 0
            asymStreak = 0
            asymRtxStreak = 0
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
            asymStreak = 0
            asymRtxStreak = 0
            healthyStreak += 1
            if (healthyStreak >= HEALTHY_RESET_STREAK) {
                recoveries = 0
            }
            return null
        }
        healthyStreak = 0

        val reason: QleaRecoveryReason? = when {
            snapshot.isBadCisAnchor() -> {
                badStreak += 1
                asymStreak = 0
                asymRtxStreak = 0
                if (badStreak >= BAD_STREAK_REQUIRED) QleaRecoveryReason.BILATERAL_ANCHOR else null
            }
            snapshot.isAsymmetricFlush() -> {
                asymStreak += 1
                badStreak = 0
                asymRtxStreak = 0
                if (asymStreak >= ASYMMETRIC_STREAK_REQUIRED) QleaRecoveryReason.ASYMMETRIC_FLUSH else null
            }
            snapshot.isAsymmetricRetransmit() -> {
                asymRtxStreak += 1
                badStreak = 0
                asymStreak = 0
                if (asymRtxStreak >= ASYMMETRIC_RTX_STREAK_REQUIRED) QleaRecoveryReason.ASYMMETRIC_RETRANSMIT else null
            }
            else -> {
                badStreak = 0
                asymStreak = 0
                asymRtxStreak = 0
                null
            }
        }
        if (reason == null) return null
        if (recoveries >= MAX_RECOVERIES_PER_STREAM) return null
        if (lastRecoveryMs != 0L && nowMs - lastRecoveryMs < RECOVERY_COOLDOWN_MS) return null

        badStreak = 0
        asymStreak = 0
        asymRtxStreak = 0
        recoveries += 1
        lastRecoveryMs = nowMs
        lastReason = reason
        return recoveries
    }

    fun reset() {
        badStreak = 0
        asymStreak = 0
        asymRtxStreak = 0
        healthyStreak = 0
        idleSinceMs = 0L
        recoveries = 0
        lastRecoveryMs = 0L
        lastReason = null
    }

    companion object {
        const val MIN_STRONG_RSSI_DBM = -65
        const val MIN_BAD_RTX_PCT = 45.0
        const val MIN_BAD_LOST_PER_S = 8.0
        const val MIN_ASYMMETRIC_LOST_PER_S = 5.0
        const val MIN_ASYMMETRIC_RTX_PCT = 25.0
        const val ASYMMETRIC_RTX_FLOOR_PCT = 5.0
        const val MIN_ASYMMETRIC_UNACKED_PER_S = 5.0
        const val ASYMMETRIC_FLUSH_RATIO = 3.0
        const val HEALTHY_LOST_PER_S = 2.0
        const val BAD_STREAK_REQUIRED = 3
        const val ASYMMETRIC_STREAK_REQUIRED = 4
        const val ASYMMETRIC_RTX_STREAK_REQUIRED = 5
        const val HEALTHY_RESET_STREAK = 5
        const val MAX_RECOVERIES_PER_STREAM = 2
        const val RECOVERY_COOLDOWN_MS = 12_000L
        const val STREAM_STOP_RESET_MS = 4_000L
    }
}
