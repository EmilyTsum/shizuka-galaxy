// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.core

/**
 * Detects Samsung's earbud-initiated ("local acceptor") reconnect bug where
 * `bta_av_co` finishes GET_ALL_CAPABILITIES with `reconfig_needed=false` and
 * never re-sends `ReportSourceCodecState`. That freezes
 * `mCodecsSelectableCapabilities` at the pre-GETCAP snapshot (only aptX
 * Adaptive 44.1 kHz + Lossless, without SBC — the mandatory codec), which
 * leaves the stream on aptX Adaptive HQ 44.1 kHz and makes Android's
 * `setCodecConfigPreference` reject every switch with
 * "must have mandatory codec before changing".
 *
 * Waits [waitMs] so normal capability discovery can finish, then requests at
 * most one `disableOptionalCodecs` -> `enableOptionalCodecs` nudge per
 * connection to make native `bta_av_co` re-evaluate all SEPs and restore every
 * codec and sample rate without disconnecting A2DP.
 */
class AcceptorRecovery(private val waitMs: Long = 2_000L) {
    private var address: String? = null
    private var stuckSince: Long? = null
    private var attempted = false

    /**
     * Checks whether a stuck connection should be nudged now, without marking
     * the connection as attempted. Callers that want to mark attempted only
     * after `setOptionalCodecs(false)` succeeds can call [shouldRecover] and
     * then [markAttempted].
     */
    fun shouldRecover(codec: ActiveCodec?, nowMs: Long, musicActive: Boolean = false): Boolean {
        if (codec == null) {
            address = null
            stuckSince = null
            attempted = false
            return false
        }
        if (address == null || !codec.address.equals(address, ignoreCase = true)) {
            address = codec.address
            stuckSince = null
            attempted = false
        }
        if (!isMissingMandatoryCodec(codec)) {
            stuckSince = null
            return false
        }
        if (attempted) return false
        val since = stuckSince ?: run {
            stuckSince = nowMs
            if (waitMs > 0L) return false
            nowMs
        }
        if (musicActive || codec.playing) return false
        return nowMs - since >= waitMs
    }

    /** Marks the current connection as already nudged so recovery will not repeat. */
    fun markAttempted() {
        attempted = true
    }

    /** Clears the attempted flag (e.g. if the nudge call failed before taking effect). */
    fun resetAttempt() {
        attempted = false
    }

    /** Returns true once when a stuck connection should be nudged now. */
    fun step(codec: ActiveCodec?, nowMs: Long, musicActive: Boolean = false): Boolean {
        if (!shouldRecover(codec, nowMs, musicActive)) return false
        attempted = true
        return true
    }

    companion object {
        fun isMissingMandatoryCodec(codec: ActiveCodec): Boolean =
            codec.choices.isNotEmpty() && codec.choices.none { it.family == "sbc" }
    }
}
