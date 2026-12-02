// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import dev.shizuka.galaxy.core.ActiveCodec
import dev.shizuka.galaxy.core.DeviceProfile
import dev.shizuka.galaxy.core.QlockState
import dev.shizuka.galaxy.root.GraphGuard.Action
import dev.shizuka.galaxy.root.GraphGuard.Check
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

class GraphGuardTest {
    private val root = File(System.getenv("SHIZUKA_ROOT") ?: "..")
    private val profile = DeviceProfile.parse(File(root, "profiles/samsung-sm-s931z-dzif/device.json").readText())
    private val hq96 = ActiveCodec("AA:BB:CC:DD:EE:FF", "Air6", 7, 96000, 24, 4096)
    private val lock5 = QualityLockController.Decision(null, 5, 3)
    private val off = QualityLockController.Decision(null, 0, 3)

    private fun hook(inits: Long, rate: Long = 3, armed: Boolean = true, level: Long = 5, ok: Boolean = true) = QlockState(
        sequence = 2, fills = inits, fillLevel = 0, fillExpectedRate = 0, fillStripped = 0, initRate = rate,
        initMode = 0x1197, initR3 = 0, allocRc = 0, sendRc = 0, ack = 1, ackStatus = 0, applied = 0, failed = 0,
        rateMismatch = 0, lastResult = 0, lastChangeNs = 0, fillPort = 0x4001, inits = inits, initPort = 0x4001,
        initOk = ok, initArmed = armed, initLevel = level, unarmedInits = 0,
    )

    @Test
    fun judgesTheOpenGraphAgainstTheSetting() {
        assertEquals(Check.OK, GraphGuard.check(profile, hq96, lock5, hook(1)))
        assertEquals(Check.WRONG, GraphGuard.check(profile, hq96, lock5, hook(1, armed = false, level = 0))) // stale "0"
        assertEquals(Check.WRONG, GraphGuard.check(profile, hq96, lock5, hook(1, level = 0)))  // rate mismatch: no SET_CFG
        assertEquals(Check.WRONG, GraphGuard.check(profile, hq96, lock5, hook(1, level = 3)))  // level changed since
        assertEquals(Check.WRONG, GraphGuard.check(profile, hq96, off, hook(1, level = 0)))    // stripped, lock now off
        assertEquals(Check.OK, GraphGuard.check(profile, hq96, off, hook(1, armed = false, level = 0)))
        assertEquals(Check.STALE, GraphGuard.check(profile, hq96, lock5, hook(1, rate = 1)))   // INIT of the old 48k setting
        assertEquals(Check.INIT_FAILED, GraphGuard.check(profile, hq96, lock5, hook(1, ok = false)))
        assertEquals(Check.NONE, GraphGuard.check(profile, hq96, lock5, hook(0)))
    }

    @Test
    fun waitsForAStableCodecAndJudgesEachInitOnce() {
        val g = GraphGuard(profile)
        val bad = hook(4, armed = false, level = 0)
        assertEquals(Action.NONE, g.step(0, hq96, lock5, 100, bad))       // codec just appeared
        assertEquals(Action.NONE, g.step(2999, hq96, lock5, 100, bad))
        assertEquals(Action.RESTART, g.step(3000, hq96, lock5, 100, bad))
        assertEquals(Action.NONE, g.step(4000, hq96, lock5, 100, bad))    // same INIT: once
        assertEquals(Action.NONE, g.step(5000, hq96, lock5, 100, hook(5))) // the new graph got it
        assertEquals(Check.OK, g.lastCheck)
        assertEquals(1, g.restarts)
    }

    @Test
    fun givesUpAfterTwoAttemptsForTheSameSetting() {
        val g = GraphGuard(profile)
        g.step(0, hq96, lock5, 100, null)
        assertEquals(Action.RESTART, g.step(3000, hq96, lock5, 100, hook(1, level = 0)))
        assertEquals(Action.RESTART, g.step(4000, hq96, lock5, 100, hook(2, level = 0)))
        assertEquals(Action.GIVE_UP, g.step(5000, hq96, lock5, 100, hook(3, level = 0)))
        // A new setting gets fresh attempts.
        assertEquals(Action.RESTART, g.step(6000, hq96, QualityLockController.Decision(null, 4, 3), 100, hook(3, level = 0)))
    }

    @Test
    fun ignoresCodecsTheHookDoesNotSee() {
        val g = GraphGuard(profile)
        val sbc = ActiveCodec("AA:BB:CC:DD:EE:FF", "Air6", 0, 44100, 16, 0)
        g.step(0, sbc, off, 100, hook(1, rate = 2))
        assertEquals(Action.NONE, g.step(9000, sbc, off, 100, hook(1, rate = 2)))
    }
}
