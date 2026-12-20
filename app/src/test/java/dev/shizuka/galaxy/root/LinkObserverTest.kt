// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkObserverTest {
    @Test
    fun pauseGraceWindowDelaysStopUntilElapsed() {
        assertFalse(LinkObserver.shouldStopDsplogForPause(streaming = true, pausedSinceMs = 1_000L, nowMs = 20_000L))
        assertFalse(LinkObserver.shouldStopDsplogForPause(streaming = false, pausedSinceMs = 0L, nowMs = 20_000L))
        assertFalse(
            LinkObserver.shouldStopDsplogForPause(
                streaming = false,
                pausedSinceMs = 10_000L,
                nowMs = 10_000L + LinkObserver.PAUSE_GRACE_MS - 1L,
            ),
        )
        assertTrue(
            LinkObserver.shouldStopDsplogForPause(
                streaming = false,
                pausedSinceMs = 10_000L,
                nowMs = 10_000L + LinkObserver.PAUSE_GRACE_MS,
            ),
        )
    }

    @Test
    fun formatQleaModeTagExcludesOscillatingProfile() {
        assertEquals(
            "qlea HQ5_LOSSLESS qhs=5 -> Lossless",
            LinkObserver.formatQleaModeTag("HQ5_LOSSLESS", 5, true),
        )
        assertEquals(
            "qlea HQ3 -> Lossy",
            LinkObserver.formatQleaModeTag("HQ3", null, false),
        )
        assertNull(LinkObserver.formatQleaModeTag(null, 5, true))
        assertNull(LinkObserver.formatQleaModeTag("HQ5_LOSSLESS", 5, null))
    }

    @Test
    fun modeTransitionLoggingDeduplicatesAndRateLimits() {
        val tagA = "qlea HQ5_LOSSLESS qhs=5 -> Lossless"
        val tagB = "qlea HQ6_LOSSLESS qhs=6 -> Lossless"

        // First transition logs immediately.
        assertTrue(LinkObserver.shouldLogModeTransition(tagA, null, nowMs = 1_000L, lastLoggedAtMs = 0L))
        // Identical tag never logs again.
        assertFalse(LinkObserver.shouldLogModeTransition(tagA, tagA, nowMs = 5_000L, lastLoggedAtMs = 1_000L))
        // Different tag within min interval is rate-limited.
        assertFalse(
            LinkObserver.shouldLogModeTransition(
                tagB,
                tagA,
                nowMs = 1_000L + LinkObserver.MODE_LOG_MIN_INTERVAL_MS - 1L,
                lastLoggedAtMs = 1_000L,
            ),
        )
        // Different tag at or after min interval is logged.
        assertTrue(
            LinkObserver.shouldLogModeTransition(
                tagB,
                tagA,
                nowMs = 1_000L + LinkObserver.MODE_LOG_MIN_INTERVAL_MS,
                lastLoggedAtMs = 1_000L,
            ),
        )
    }

    @Test
    fun parseThreadStatHandlesSpacesAndParensInComm() {
        // Fields after ") ": 0=state 1=ppid 2=pgrp 3=session 4=tty 5=tpgid 6=flags 7=minflt 8=cminflt 9=majflt 10=cmajflt 11=utime
        val line = "29027 (audio (dsp) thr) R 1 29025 0 0 -1 4194368 10 0 0 0 1525 12 0 0 20 0 4 0 12345"
        val stat = LinkObserver.parseThreadStat(line)
        assertEquals(LinkObserver.ThreadStat('R', 1525L), stat)
        assertNull(LinkObserver.parseThreadStat("malformed line"))
        assertNull(LinkObserver.parseThreadStat("1 (short) S 0 0 0"))
        assertNull(LinkObserver.parseThreadStat("1 (badutime) R 1 2 3 4 5 6 7 8 9 10 notnum"))
    }

    @Test
    fun hasRunningThreadChecksRState() {
        assertFalse(LinkObserver.hasRunningThread(emptyMap()))
        assertFalse(
            LinkObserver.hasRunningThread(
                mapOf(1 to LinkObserver.ThreadStat('S', 10L), 2 to LinkObserver.ThreadStat('D', 20L)),
            ),
        )
        assertTrue(
            LinkObserver.hasRunningThread(
                mapOf(1 to LinkObserver.ThreadStat('S', 10L), 2 to LinkObserver.ThreadStat('R', 20L)),
            ),
        )
    }

    @Test
    fun hasSpinningThreadDetectsBusyLoopOnly() {
        // sampleMs=250, clkTck=100, threshold=40% -> 10 ticks required.
        val before = mapOf(
            1 to LinkObserver.ThreadStat('S', 100L),
            2 to LinkObserver.ThreadStat('R', 200L),
            3 to LinkObserver.ThreadStat('R', 50L),
        )
        val below = mapOf(
            1 to LinkObserver.ThreadStat('S', 100L),
            2 to LinkObserver.ThreadStat('R', 209L),
        )
        assertFalse(LinkObserver.hasSpinningThread(before, below, sampleMs = 250L, clkTck = 100L))

        val atThreshold = mapOf(
            1 to LinkObserver.ThreadStat('S', 100L),
            2 to LinkObserver.ThreadStat('R', 210L),
        )
        assertTrue(LinkObserver.hasSpinningThread(before, atThreshold, sampleMs = 250L, clkTck = 100L))

        // Exited TID (3) missing from `after` is ignored.
        val onlyExited = mapOf(1 to LinkObserver.ThreadStat('S', 100L))
        assertFalse(LinkObserver.hasSpinningThread(before, onlyExited, sampleMs = 250L, clkTck = 100L))

        // Non-positive sampleMs, clkTck, or threshold returns false.
        assertFalse(LinkObserver.hasSpinningThread(before, atThreshold, sampleMs = 0L, clkTck = 100L))
        assertFalse(LinkObserver.hasSpinningThread(before, atThreshold, sampleMs = 250L, clkTck = 0L))
        assertFalse(LinkObserver.hasSpinningThread(before, atThreshold, sampleMs = 250L, clkTck = 100L, thresholdPercent = 0L))
    }
}
