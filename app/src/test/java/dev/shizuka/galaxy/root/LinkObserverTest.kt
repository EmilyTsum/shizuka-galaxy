// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import dev.shizuka.galaxy.root.LinkObserver.Companion.ThreadStat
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
        // utime (1525) + stime (12) = 1537 total CPU ticks.
        assertEquals(ThreadStat('R', 1537L), stat)
        assertNull(LinkObserver.parseThreadStat("malformed line"))
        assertNull(LinkObserver.parseThreadStat("1 (short) S 0 0 0"))
        assertNull(LinkObserver.parseThreadStat("1 (badutime) R 1 2 3 4 5 6 7 8 9 10 notnum"))
    }

    @Test
    fun hasRunningThreadChecksRState() {
        assertFalse(LinkObserver.hasRunningThread(emptyMap()))
        assertFalse(
            LinkObserver.hasRunningThread(
                mapOf(1 to ThreadStat('S', 10L), 2 to ThreadStat('D', 20L)),
            ),
        )
        assertTrue(
            LinkObserver.hasRunningThread(
                mapOf(1 to ThreadStat('S', 10L), 2 to ThreadStat('R', 20L)),
            ),
        )
    }

    @Test
    fun hasSpinningThreadDetectsBusyLoopOnly() {
        // sampleMs=500, clkTck=100, threshold=60% -> 30 ticks required (or 60 ticks over 1000 ms).
        assertEquals(60L, LinkObserver.SPIN_THRESHOLD_PERCENT)
        val before = mapOf(
            1 to ThreadStat('S', 100L),
            2 to ThreadStat('R', 200L),
            3 to ThreadStat('R', 50L),
        )
        // A thread around 52% CPU must not be treated as spinning.
        val active = mapOf(
            1 to ThreadStat('S', 100L),
            2 to ThreadStat('R', 226L),
        )
        assertFalse(LinkObserver.hasSpinningThread(before, active, sampleMs = 500L, clkTck = 100L))

        // Just below the 60% threshold (29/50 = 58%) is still not spinning.
        val below = mapOf(
            1 to ThreadStat('S', 100L),
            2 to ThreadStat('R', 229L),
        )
        assertFalse(LinkObserver.hasSpinningThread(before, below, sampleMs = 500L, clkTck = 100L))

        // A thread at >=60% (30/50 ticks) while idle is classified as spinning.
        val atThreshold = mapOf(
            1 to ThreadStat('S', 100L),
            2 to ThreadStat('R', 230L),
        )
        assertTrue(LinkObserver.hasSpinningThread(before, atThreshold, sampleMs = 500L, clkTck = 100L))
        val busyLoop = mapOf(
            1 to ThreadStat('S', 100L),
            2 to ThreadStat('R', 300L),
        )
        assertTrue(LinkObserver.hasSpinningThread(before, busyLoop, sampleMs = 1_000L, clkTck = 100L))

        // Exited TID (3) missing from `after` is ignored.
        val onlyExited = mapOf(1 to ThreadStat('S', 100L))
        assertFalse(LinkObserver.hasSpinningThread(before, onlyExited, sampleMs = 1_000L, clkTck = 100L))

        // Non-positive sampleMs, clkTck, or threshold returns false.
        assertFalse(LinkObserver.hasSpinningThread(before, atThreshold, sampleMs = 0L, clkTck = 100L))
        assertFalse(LinkObserver.hasSpinningThread(before, atThreshold, sampleMs = 1_000L, clkTck = 0L))
        assertFalse(LinkObserver.hasSpinningThread(before, atThreshold, sampleMs = 1_000L, clkTck = 100L, thresholdPercent = 0L))
    }

    @Test
    fun daemonRestartDeferredWhileStreamingOrInCall() {
        assertFalse(LinkObserver.shouldDeferDaemonRestart(streaming = false, phoneState = 0))
        assertTrue(LinkObserver.shouldDeferDaemonRestart(streaming = false, phoneState = 1))
        assertTrue(LinkObserver.shouldDeferDaemonRestart(streaming = false, phoneState = 2))
        assertTrue(LinkObserver.shouldDeferDaemonRestart(streaming = true, phoneState = 0))
        assertTrue(LinkObserver.shouldDeferDaemonRestart(streaming = true, phoneState = 1))
    }

    @Test
    fun ensureWatchedDeferredOnlyInCall() {
        assertFalse(LinkObserver.shouldDeferEnsureWatched(phoneState = 0))
        assertTrue(LinkObserver.shouldDeferEnsureWatched(phoneState = 1))
        assertTrue(LinkObserver.shouldDeferEnsureWatched(phoneState = 2))
    }
}
