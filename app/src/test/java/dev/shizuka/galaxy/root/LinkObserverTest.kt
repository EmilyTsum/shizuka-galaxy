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
}
