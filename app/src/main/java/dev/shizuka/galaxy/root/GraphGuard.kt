// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import dev.shizuka.galaxy.core.ActiveCodec
import dev.shizuka.galaxy.core.DeviceProfile
import dev.shizuka.galaxy.core.QlockState

/**
 * Design #21: checks that the encoder graph the HAL last opened got what the
 * current setting asks for, and either updates `br_level` live in place
 * ([Action.LIVE_UPDATE] via AGM when changing between locked levels 1..5 on an
 * already-armed graph) or asks for a stream restart ([Action.RESTART] via
 * [StreamRestart]) when the IMCL link state itself must change (OFF <-> ON or
 * rate mismatch).
 *
 * Only judged once the codec has been stable for [stableMs], so an INIT that
 * belongs to a switch Android is still carrying out is not mistaken for a
 * failure, and at most [maxAttempts] restarts per (codec, control line).
 */
class GraphGuard(
    private val profile: DeviceProfile,
    private val stableMs: Long = 3000,
    private val maxAttempts: Int = 2,
) {
    enum class Check { NONE, OK, STALE, INIT_FAILED, WRONG }
    enum class Action { NONE, LIVE_UPDATE, RESTART, GIVE_UP }

    private var codecKey: String? = null
    private var codecSince = 0L
    private var judged: String? = null
    private var target: String? = null
    private var attempts = 0
    private var liveGraph: String? = null
    private var liveLevel = 0

    var lastCheck = Check.NONE
        private set
    var restarts = 0
        private set
    var liveUpdates = 0
        private set

    fun reset() {
        codecKey = null
        codecSince = 0L
        judged = null
        target = null
        attempts = 0
        liveGraph = null
        liveLevel = 0
        lastCheck = Check.NONE
    }

    fun step(
        now: Long,
        codec: ActiveCodec?,
        decision: QualityLockController.Decision,
        halPid: Int?,
        hook: QlockState?,
        inCall: Boolean = false,
    ): Action {
        if (codec == null) {
            reset()
            return Action.NONE
        }
        val key = "${codec.address}/${codec.type}/${codec.sampleRateHz}/${codec.bitsPerSample}/${codec.specific1}"
        if (key != codecKey) {
            codecKey = key
            codecSince = now
        }
        if (!profile.hookSees(codec)) {
            lastCheck = Check.NONE
            judged = null
            return Action.NONE
        }
        if (hook == null || halPid == null) return Action.NONE
        if (inCall) return Action.NONE
        if (now - codecSince < stableMs) return Action.NONE
        val t = "$key ${decision.line}"
        if (t != target) {
            target = t
            attempts = 0
        }
        val graphId = "$halPid#${hook.inits}"
        val j = "$t $graphId ${if (codec.playing) "play" else "idle"}"
        if (j == judged) return Action.NONE
        judged = j
        val currentLevel = if (graphId == liveGraph) liveLevel else hook.initLevel.toInt()
        lastCheck = check(profile, codec, decision, hook, currentLevel)
        if (lastCheck != Check.WRONG) {
            if (lastCheck == Check.OK) attempts = 0
            return Action.NONE
        }
        // Changing between locked levels 1..5 on an already-armed graph does not
        // need to reopen the graph: the IMCL feedback link is already stripped.
        // Level 0 means the graph has not had its level applied yet (One UI 9
        // has no encoder INIT SET_CFG, so the helper applies it live via AGM).
        if (decision.level in 1..5 && hook.initArmed && hook.initOk && currentLevel in 0..5) {
            return if (codec.playing) Action.LIVE_UPDATE else Action.NONE
        }
        // Never suspend A2DP while idle; wait until playback resumes (which changes [j]).
        if (!codec.playing) return Action.NONE
        if (attempts >= maxAttempts) return Action.GIVE_UP
        attempts++
        restarts++
        return Action.RESTART
    }

    /** Records that [LiveLevelUpdater] applied [level] to the open graph without a restart. */
    fun recordLiveApplied(halPid: Int, inits: Long, level: Int) {
        liveGraph = "$halPid#$inits"
        liveLevel = level
        lastCheck = Check.OK
        attempts = 0
        liveUpdates++
    }

    /**
     * Called when [Action.LIVE_UPDATE] could not update the active graph and the
     * caller wants to fall back to a stream restart (while playback is active).
     * Returns true if a restart is still within [maxAttempts].
     */
    fun fallbackRestart(): Boolean {
        if (attempts >= maxAttempts) return false
        attempts++
        restarts++
        return true
    }

    companion object {
        fun check(
            profile: DeviceProfile,
            codec: ActiveCodec,
            decision: QualityLockController.Decision,
            hook: QlockState,
            effectiveLevel: Int = hook.initLevel.toInt(),
        ): Check {
            if (hook.inits == 0L) return Check.NONE
            val rate = profile.initRateCodes[codec.sampleRateHz]
            // An INIT for another rate is from an earlier setting; the current one has not opened yet.
            if (rate == null || hook.initRate.toInt() != rate) return Check.STALE
            if (!hook.initOk) return Check.INIT_FAILED
            val good = if (decision.level > 0) hook.initArmed && effectiveLevel == decision.level
            else !hook.initArmed
            return if (good) Check.OK else Check.WRONG
        }
    }
}
