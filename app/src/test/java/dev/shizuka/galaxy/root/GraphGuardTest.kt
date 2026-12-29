// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import dev.shizuka.galaxy.core.ActiveCodec
import dev.shizuka.galaxy.core.DeviceProfile
import dev.shizuka.galaxy.core.LockMode
import dev.shizuka.galaxy.core.QlockState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GraphGuardTest {
    private val profile = DeviceProfile(
        id = "test",
        audioHalService = "vendor.audio-hal-aidl",
        adaptiveType = 7,
        losslessType = 12,
        adaptiveHq = 4096L,
        initRateCodes = mapOf(44100 to 2, 48000 to 1, 96000 to 3),
    )

    private val hq96 = ActiveCodec("AA:BB:CC:DD:EE:FF", "Air6 Pro", 7, 96000, 24, 4096L, playing = true)
    private val hq96Idle = hq96.copy(playing = false)

    private fun hook(inits: Long = 1, rate: Long = 3, armed: Boolean = true, level: Long = 5, ok: Boolean = true) =
        QlockState(
            sequence = 2, fills = 1, fillLevel = level, fillExpectedRate = rate, fillStripped = if (armed) 1 else 0,
            initRate = rate, initMode = 0x1197, initR3 = 0, allocRc = 0, sendRc = 0, ack = 1, ackStatus = 0,
            applied = 1, failed = 0, rateMismatch = 0, lastResult = 1, lastChangeNs = 1,
            fillPort = 0x2012, inits = inits, initPort = 0x2012, initOk = ok, initArmed = armed,
            initLevel = level, unarmedInits = 0,
        )

    @Test
    fun armedLevelChangeUsesLiveUpdateWithoutRestart() {
        val g = GraphGuard(profile, stableMs = 1000)
        val d5 = QualityLockController.Decision(LockMode.HQ96, 5, 3)
        val d3 = QualityLockController.Decision(LockMode.HQ96, 3, 3)
        val d4 = QualityLockController.Decision(LockMode.HQ96, 4, 3)
        val h = hook(inits = 1, level = 5)

        assertEquals(GraphGuard.Action.NONE, g.step(0, hq96, d5, 100, h))
        assertEquals(GraphGuard.Action.NONE, g.step(2000, hq96, d5, 100, h))
        assertEquals(GraphGuard.Check.OK, g.lastCheck)

        // Level 5 -> 3 on same armed graph requests LIVE_UPDATE, not RESTART.
        assertEquals(GraphGuard.Action.LIVE_UPDATE, g.step(3000, hq96, d3, 100, h))
        assertEquals(0, g.restarts)
        g.recordLiveApplied(100, 1, 3)
        assertEquals(GraphGuard.Check.OK, g.lastCheck)
        assertEquals(1, g.liveUpdates)
        assertEquals(GraphGuard.Action.NONE, g.step(4000, hq96, d3, 100, h))

        // Another live change 3 -> 4 also uses LIVE_UPDATE.
        assertEquals(GraphGuard.Action.LIVE_UPDATE, g.step(5000, hq96, d4, 100, h))
        g.recordLiveApplied(100, 1, 4)
        assertEquals(2, g.liveUpdates)
        assertEquals(0, g.restarts)

        // New graph INIT invalidates liveLevel and checks the new hook.initLevel.
        val hNew = hook(inits = 2, level = 4)
        assertEquals(GraphGuard.Action.NONE, g.step(6000, hq96, d4, 100, hNew))
        assertEquals(GraphGuard.Check.OK, g.lastCheck)
    }

    @Test
    fun offToOnAndOnToOffStillRestart() {
        val g = GraphGuard(profile, stableMs = 1000)
        val d5 = QualityLockController.Decision(LockMode.HQ96, 5, 3)
        val d0 = QualityLockController.Decision(LockMode.HQ96, 0, 3)

        // OFF -> ON requires IMCL strip at graph open -> RESTART.
        val unarmed = hook(inits = 1, armed = false, level = 0)
        assertEquals(GraphGuard.Action.NONE, g.step(0, hq96, d5, 100, unarmed))
        assertEquals(GraphGuard.Action.RESTART, g.step(2000, hq96, d5, 100, unarmed))
        assertEquals(1, g.restarts)

        // ON -> OFF requires restoring IMCL at graph open -> RESTART.
        val armed = hook(inits = 2, armed = true, level = 5)
        assertEquals(GraphGuard.Action.RESTART, g.step(3000, hq96, d0, 100, armed))
        assertEquals(2, g.restarts)
    }

    @Test
    fun liveUpdateFallbackRespectsMaxAttempts() {
        val g = GraphGuard(profile, stableMs = 1000, maxAttempts = 1)
        val d3 = QualityLockController.Decision(LockMode.HQ96, 3, 3)
        val h = hook(inits = 1, level = 5)

        g.step(0, hq96, d3, 100, h)
        assertEquals(GraphGuard.Action.LIVE_UPDATE, g.step(2000, hq96, d3, 100, h))
        assertTrue(g.fallbackRestart())
        assertEquals(1, g.restarts)
        assertFalse(g.fallbackRestart())
    }

    @Test
    fun idleArmedLevelChangeWaitsUntilPlaybackResumes() {
        val g = GraphGuard(profile, stableMs = 1000)
        val d3 = QualityLockController.Decision(LockMode.HQ96, 3, 3)
        val h = hook(inits = 1, level = 5)

        assertEquals(GraphGuard.Action.NONE, g.step(0, hq96Idle, d3, 100, h))
        assertEquals(GraphGuard.Action.NONE, g.step(2000, hq96Idle, d3, 100, h))
        assertEquals(0, g.restarts)
        // Once playback resumes on the same graph, LIVE_UPDATE fires immediately.
        assertEquals(GraphGuard.Action.LIVE_UPDATE, g.step(3000, hq96, d3, 100, h))
    }

    @Test
    fun idleRestartWaitsUntilPlaybackStarts() {
        val g = GraphGuard(profile, stableMs = 1000)
        val d5 = QualityLockController.Decision(LockMode.HQ96, 5, 3)
        val unarmed = hook(inits = 1, armed = false, level = 0)

        assertEquals(GraphGuard.Action.NONE, g.step(0, hq96Idle, d5, 100, unarmed))
        // Still idle after stableMs: must NOT suspend A2DP while idle.
        assertEquals(GraphGuard.Action.NONE, g.step(2000, hq96Idle, d5, 100, unarmed))
        assertEquals(GraphGuard.Check.WRONG, g.lastCheck)
        assertEquals(0, g.restarts)

        // Once playback starts, RESTART fires without having burned an attempt while idle.
        assertEquals(GraphGuard.Action.RESTART, g.step(3000, hq96, d5, 100, unarmed))
        assertEquals(1, g.restarts)
    }

    @Test
    fun inCallDoesNotLatchOrIncrementAttempts() {
        val g = GraphGuard(profile, stableMs = 1000, maxAttempts = 1)
        val d5 = QualityLockController.Decision(LockMode.HQ96, 5, 3)
        val unarmed = hook(inits = 1, armed = false, level = 0)

        assertEquals(GraphGuard.Action.NONE, g.step(0, hq96, d5, 100, unarmed, inCall = true))
        assertEquals(GraphGuard.Action.NONE, g.step(2000, hq96, d5, 100, unarmed, inCall = true))
        assertEquals(GraphGuard.Check.NONE, g.lastCheck)
        assertEquals(0, g.restarts)

        // After the call ends, the same graph is judged and triggers RESTART cleanly.
        assertEquals(GraphGuard.Action.RESTART, g.step(3000, hq96, d5, 100, unarmed, inCall = false))
        assertEquals(1, g.restarts)
    }

    @Test
    fun codecNullResetsGraphCheckToNone() {
        val g = GraphGuard(profile, stableMs = 1000)
        val d5 = QualityLockController.Decision(LockMode.HQ96, 5, 3)
        val h = hook(inits = 1, level = 5)

        g.step(0, hq96, d5, 100, h)
        g.step(2000, hq96, d5, 100, h)
        assertEquals(GraphGuard.Check.OK, g.lastCheck)

        // Switching to LE Audio / disconnecting sets codec == null -> graph resets to NONE.
        assertEquals(GraphGuard.Action.NONE, g.step(3000, null, QualityLockController.Decision(null, 0, 0), 100, null))
        assertEquals(GraphGuard.Check.NONE, g.lastCheck)
    }

    @Test
    fun notifyOpenAllowsLiveUpdateFromLevelZeroWithoutAffectingDefault() {
        val d5 = QualityLockController.Decision(LockMode.HQ96, 5, 3)
        val hZero = hook(armed = true, ok = true, level = 0, rate = 3)
        val defaultGuard = GraphGuard(profile, stableMs = 1000, notifyOpen = false)
        assertEquals(GraphGuard.Action.NONE, defaultGuard.step(0, hq96, d5, 100, hZero))
        assertEquals(GraphGuard.Action.RESTART, defaultGuard.step(2000, hq96, d5, 100, hZero))

        val notifyGuard = GraphGuard(profile, stableMs = 1000, notifyOpen = true)
        assertEquals(GraphGuard.Action.NONE, notifyGuard.step(0, hq96, d5, 100, hZero))
        assertEquals(GraphGuard.Action.LIVE_UPDATE, notifyGuard.step(2000, hq96, d5, 100, hZero))
    }
}
