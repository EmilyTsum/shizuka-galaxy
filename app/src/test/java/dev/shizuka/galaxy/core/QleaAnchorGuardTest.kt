// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QleaAnchorGuardTest {
    private val badSnap = QleaHealthSnapshot(
        ear0 = QleaEarHealth(rssiDbm = -40, retransmitPct = 62.0, lostPerS = 28.0),
        ear1 = QleaEarHealth(rssiDbm = -33, retransmitPct = 59.0, lostPerS = 26.0),
    )

    private val goodSnap = QleaHealthSnapshot(
        ear0 = QleaEarHealth(rssiDbm = -40, retransmitPct = 2.0, lostPerS = 0.0),
        ear1 = QleaEarHealth(rssiDbm = -33, retransmitPct = 3.5, lostPerS = 0.0),
    )

    @Test
    fun triggersAfterThreeConsecutiveBadTicksAndRespectsCooldownAndCap() {
        val guard = QleaAnchorGuard()
        assertNull(guard.evaluate(badSnap, 1_000L))
        assertNull(guard.evaluate(badSnap, 2_000L))
        assertEquals(1, guard.evaluate(badSnap, 3_000L))

        // Inside 12 s cooldown: never fires even after 3 bad ticks.
        for (t in 4_000L..14_000L step 1_000L) {
            assertNull("unexpected trigger at $t", guard.evaluate(badSnap, t))
        }
        // Cooldown expired at 15_000L: fires attempt 2.
        assertEquals(2, guard.evaluate(badSnap, 15_000L))

        // Max 2 attempts per stream: never fires attempt 3 even after cooldown.
        for (t in 16_000L..35_000L step 1_000L) {
            assertNull("exceeded cap at $t", guard.evaluate(badSnap, t))
        }
    }

    @Test
    fun ignoresBriefPhyTransitionSpike() {
        val guard = QleaAnchorGuard()
        assertNull(guard.evaluate(badSnap, 1_000L))
        assertNull(guard.evaluate(badSnap, 2_000L))
        assertNull(guard.evaluate(goodSnap, 3_000L))
        assertNull(guard.evaluate(badSnap, 4_000L))
        assertNull(guard.evaluate(badSnap, 5_000L))
        assertEquals(0, guard.attemptCount)
    }

    @Test
    fun ignoresWeakRssiAndTriggersAsymmetricFlushAfterFourStrongTicks() {
        val weakRssi = QleaHealthSnapshot(
            ear0 = QleaEarHealth(rssiDbm = -78, retransmitPct = 65.0, lostPerS = 20.0),
            ear1 = QleaEarHealth(rssiDbm = -40, retransmitPct = 65.0, lostPerS = 20.0),
        )
        assertFalse(weakRssi.isBadCisAnchor())
        assertFalse(weakRssi.isAsymmetricFlush())

        val singleEar = QleaHealthSnapshot(
            ear0 = QleaEarHealth(rssiDbm = -40, retransmitPct = 65.0, lostPerS = 20.0),
            ear1 = QleaEarHealth(rssiDbm = -35, retransmitPct = 3.0, lostPerS = 0.0),
        )
        assertFalse(singleEar.isBadCisAnchor())
        assertTrue(singleEar.isAsymmetricFlush())

        val weakGuard = QleaAnchorGuard()
        for (t in 1_000L..6_000L step 1_000L) {
            assertNull(weakGuard.evaluate(weakRssi, t))
        }

        val asymGuard = QleaAnchorGuard()
        assertNull(asymGuard.evaluate(singleEar, 1_000L))
        assertNull(asymGuard.evaluate(singleEar, 2_000L))
        assertNull(asymGuard.evaluate(singleEar, 3_000L))
        assertEquals(1, asymGuard.evaluate(singleEar, 4_000L))
        assertEquals(QleaRecoveryReason.ASYMMETRIC_FLUSH, asymGuard.lastReason)
    }

    @Test
    fun resetsCapAfterHealthyStreakOrStreamStop() {
        val guard = QleaAnchorGuard()
        assertNull(guard.evaluate(badSnap, 1_000L))
        assertNull(guard.evaluate(badSnap, 2_000L))
        assertEquals(1, guard.evaluate(badSnap, 3_000L))

        // 5 consecutive healthy ticks reset attempt count to 0.
        for (i in 0 until QleaAnchorGuard.HEALTHY_RESET_STREAK) {
            assertNull(guard.evaluate(goodSnap, 4_000L + i * 1_000L))
        }
        assertEquals(0, guard.attemptCount)

        // Stream stop >= 4 s also resets cap.
        assertNull(guard.evaluate(badSnap, 20_000L))
        assertNull(guard.evaluate(badSnap, 21_000L))
        assertEquals(1, guard.evaluate(badSnap, 22_000L))
        assertNull(guard.evaluate(null, 23_000L))
        assertNull(guard.evaluate(null, 27_000L))
        assertEquals(0, guard.attemptCount)
        assertTrue(badSnap.isBadCisAnchor())
    }

    @Test
    fun triggersAsymmetricRetransmitRecoveryWhenOneEarRetriesHeavilyWithoutFlushing() {
        val guard = QleaAnchorGuard()
        val rtxSkew = QleaHealthSnapshot(
            QleaEarHealth(rssiDbm = -42, retransmitPct = 32.0, lostPerS = 0.0, unackedPerS = 0.0),
            QleaEarHealth(rssiDbm = -40, retransmitPct = 2.0, lostPerS = 0.0, unackedPerS = 0.0),
        )
        assertTrue(rtxSkew.isAsymmetricRetransmit())
        for (i in 1 until QleaAnchorGuard.ASYMMETRIC_RTX_STREAK_REQUIRED) {
            assertNull(guard.evaluate(rtxSkew, i * 1_000L))
        }
        assertEquals(1, guard.evaluate(rtxSkew, QleaAnchorGuard.ASYMMETRIC_RTX_STREAK_REQUIRED * 1_000L))
        assertEquals(QleaRecoveryReason.ASYMMETRIC_RETRANSMIT, guard.lastReason)

        val unackedGuard = QleaAnchorGuard()
        val unackedSkew = QleaHealthSnapshot(
            QleaEarHealth(rssiDbm = -45, retransmitPct = 4.0, lostPerS = 0.0, unackedPerS = 6.5),
            QleaEarHealth(rssiDbm = -43, retransmitPct = 3.0, lostPerS = 0.0, unackedPerS = 0.2),
        )
        assertTrue(unackedSkew.isAsymmetricRetransmit())
        for (i in 1 until QleaAnchorGuard.ASYMMETRIC_RTX_STREAK_REQUIRED) {
            assertNull(unackedGuard.evaluate(unackedSkew, i * 1_000L))
        }
        assertEquals(1, unackedGuard.evaluate(unackedSkew, QleaAnchorGuard.ASYMMETRIC_RTX_STREAK_REQUIRED * 1_000L))
        assertEquals(QleaRecoveryReason.ASYMMETRIC_RETRANSMIT, unackedGuard.lastReason)
    }
}
