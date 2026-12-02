// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import dev.shizuka.galaxy.core.ActiveCodec
import dev.shizuka.galaxy.core.DeviceProfile
import dev.shizuka.galaxy.core.QlockState

/**
 * Design #21: checks that the encoder graph the HAL last opened got what the
 * current setting asks for, and asks for a stream restart ([A2dpRestart]) when
 * it did not.
 *
 * The usual cause is a race: Android opened the graph for a new codec before
 * the helper rewrote the control file, so the hook saw the previous line
 * (link kept although a level is set, rate mismatch, or a level that is no
 * longer wanted). A settings change during playback lands here too, which
 * applies it at once. The restart makes the HAL open a new graph, which reads
 * the corrected file.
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
    enum class Action { NONE, RESTART, GIVE_UP }

    private var codecKey: String? = null
    private var codecSince = 0L
    private var judged: String? = null
    private var target: String? = null
    private var attempts = 0

    var lastCheck = Check.NONE
        private set
    var restarts = 0
        private set

    fun step(
        now: Long,
        codec: ActiveCodec?,
        decision: QualityLockController.Decision,
        halPid: Int?,
        hook: QlockState?,
    ): Action {
        val key = codec?.let { "${it.address}/${it.type}/${it.sampleRateHz}/${it.bitsPerSample}/${it.specific1}" }
        if (key != codecKey) {
            codecKey = key
            codecSince = now
        }
        if (codec == null || hook == null || halPid == null || !profile.hookSees(codec)) return Action.NONE
        if (now - codecSince < stableMs) return Action.NONE
        val t = "$key ${decision.line}"
        if (t != target) {
            target = t
            attempts = 0
        }
        val j = "$t $halPid#${hook.inits}"
        if (j == judged) return Action.NONE
        judged = j
        lastCheck = check(profile, codec, decision, hook)
        if (lastCheck != Check.WRONG) {
            if (lastCheck == Check.OK) attempts = 0
            return Action.NONE
        }
        if (attempts >= maxAttempts) return Action.GIVE_UP
        attempts++
        restarts++
        return Action.RESTART
    }

    companion object {
        fun check(profile: DeviceProfile, codec: ActiveCodec, decision: QualityLockController.Decision, hook: QlockState): Check {
            if (hook.inits == 0L) return Check.NONE
            val rate = profile.initRateCodes[codec.sampleRateHz]
            // An INIT for another rate is from an earlier setting; the current one has not opened yet.
            if (rate == null || hook.initRate.toInt() != rate) return Check.STALE
            if (!hook.initOk) return Check.INIT_FAILED
            val good = if (decision.level > 0) hook.initArmed && hook.initLevel.toInt() == decision.level
            else !hook.initArmed
            return if (good) Check.OK else Check.WRONG
        }
    }
}
